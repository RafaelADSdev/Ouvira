package app.ouvira

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

internal data class CloudPanel(
    val profiles:List<CloudProfile> = emptyList(),
    val link:CloudLink?=null,
    val devices:List<CloudDevice> = emptyList(),
    val view:CloudView=CloudView(emptyList(),emptyList()),
    val signedIn:Boolean=false,
    val note:String=""
)

internal sealed interface SyncAction {
    data object Reload:SyncAction
    data class Bind(val profile:String?,val name:String,val label:String):SyncAction
    data class Revoke(val device:String):SyncAction
    data class Upload(val session:SavedSession,val previous:CloudDoc?):SyncAction
    data class Delete(val doc:CloudDoc):SyncAction
    data class Resolve(val edit:CloudEdit,val both:Boolean):SyncAction
    data class Copy(val doc:CloudDoc):SyncAction
    data object Refresh:SyncAction
}

// Keep networking out of Compose and reject actions that were prepared for another account.
internal class SyncCenter(private val vm:LibraryModel) {
    private val app=vm.app
    private val local=app.profiles.active
    private var identity:Pair<String,String>?=null
    private var selected:CloudLink?=null
    private val mutex=Mutex()

    suspend fun perform(action:SyncAction)=withContext(Dispatchers.IO) {
        mutex.withLock {
            try { runAction(action) }
            catch(e:CancellationException){throw e}
            catch(e:CloudFailure){ CloudPanel(note=e.explanation) }
            catch(_:Exception){CloudPanel(note="Não foi possível acessar a conta. Confira a conexão e tente novamente.")}
        }
    }
    private suspend fun runAction(action:SyncAction):CloudPanel {
        check(local===app.profiles.active)
        val session=OuviraAccount.session(app,local.id) ?: return CloudPanel()
        val owner=session.baseUrl to session.userId
        val api=CloudHttp(session.baseUrl,session.publicKey,session.accessToken)
        val binding=CloudBinding(app,session.baseUrl,session.userId,local.id)
        if(action!=SyncAction.Reload && (owner!=identity || selected!=binding.current()))
            return CloudPanel(note="A conta ou o perfil mudou. Abra a sincronização novamente.")
        identity=owner
        val profiles=api.profiles()
        if(action is SyncAction.Bind && binding.current()==null)
            binding.bind(api,action.profile,action.name,action.label)
        val link=binding.current()
        selected=link
        if(link==null)return CloudPanel(profiles,signedIn=true)
        val info=if(profiles.none { it.id==link.profile })api.profiles() else profiles
        var devices=if(info.any { it.id==link.profile })link.devices(api) else emptyList()
        return binding.ledger(app,link).use { db->
            fun detached(reason:String):CloudPanel {
                db.forget()
                binding.clear()
                selected=null
                return CloudPanel(info,signedIn=true,note=reason)
            }
            if(devices.none { it.id==link.device && !it.revoked })
                return@use detached("Vínculo encerrado. As sessões salvas no aparelho foram preservadas.")
            var message=""
            try {
                check(local===app.profiles.active)
                when(action) {
                    is SyncAction.Revoke->{
                        link.revoke(api,action.device)
                        if(action.device==link.device)return@use detached("Aparelho desvinculado. Suas sessões locais continuam disponíveis.")
                        devices=link.devices(api)
                    }
                    is SyncAction.Upload->{
                        val queue=QueueEnvelope.from(action.session,app.personalIndex())
                        db.enqueue(CloudEdit(action.previous?.id ?: syncId(),action.previous?.version ?: 0,queue))
                    }
                    is SyncAction.Delete->db.enqueue(CloudEdit(action.doc.id,action.doc.version,null))
                    is SyncAction.Resolve->db.resolve(action.edit,action.both)
                    else->Unit
                }
                val sync=CloudSync(db,link,api)
                // Pending changes were confirmed earlier. Opening the screen only pulls.
                if(action is SyncAction.Reload || action is SyncAction.Bind || action is SyncAction.Copy)sync.receive()
                else if(action !is SyncAction.Revoke)sync.exchange()
                if(action is SyncAction.Copy) {
                    val upToDate=db.view().documents.firstOrNull { it.id==action.doc.id }
                    if(upToDate!=action.doc)message="A fila mudou em outro aparelho. Revise a nova versão."
                    else {
                        val saved=requireNotNull(action.doc.body).local(app.personalIndex())
                        check(local===app.profiles.active)
                        vm.dao.saveSession(saved)
                        message="Cópia disponível em Sessões salvas. Sua reprodução continua como estava."
                    }
                } else if(action !is SyncAction.Reload)message="Sincronização concluída."
            } catch(e:CancellationException){throw e}
            catch(e:CloudFailure){message=e.explanation}
            catch(_:IllegalArgumentException){message="Confira as faixas e os metadados. Remova links, e-mails e caminhos. O limite é de 500 músicas."}
            catch(_:IOException){message="Conexão interrompida. Toque em Sincronizar para retomar os envios pendentes."}
            catch(_:Exception){message="Não foi possível concluir a operação. As sessões locais foram preservadas."}
            CloudPanel(info,link,devices,db.view(),true,message)
        }
    }
}
