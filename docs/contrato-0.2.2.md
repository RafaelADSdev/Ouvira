# Contrato de integração 0.2.2

Partir de [sync-v1](sync-v1.md) e aplicar 001_access.sql, 002_sync.sql e depois as novas migrações numeradas. Cada uma de 003 a 006 deve funcionar sobre 001 e 002 sem depender das outras três. Cada frente testa suas funções com um arquivo Node .test.mjs aceitando o caminho do PGlite como em sync.test.mjs. Usar apenas dados sintéticos. Não alterar a VPS, credenciais, o Gradle ou outras frentes.

Cada endpoint externo é uma função PostgreSQL em public.ouvira_<prefixo>_<verbo> com search_path fixo, autenticação auth.uid(), verificação de propriedade (ouvira.need_profile) e de aparelho ativo em ouvira.sync_devices do perfil. Para grupos verificar pertencimento e permissões também no servidor. Restringir EXECUTE a authenticated, revogar privilégios de public, anon, service_role e privilégios padrão nas novas tabelas privadas com RLS. Nenhum áudio, caminho, ID local, e-mail ou token em payload de músicas. Usar JSON de resposta em objeto e nomes de parâmetros p_profile e p_device (uuid) mais os específicos de cada operação. O prefixo inclui o separador após ouvira_.

Astra implementa em package app.ouvira o acesso comum no Android

```kotlin
internal class LinkedCloud {
    val profile: String  // UUID do perfil remoto
    val device: String   // UUID do dispositivo vinculado
    suspend fun call(method:String, body:org.json.JSONObject=org.json.JSONObject()):org.json.JSONObject
}
internal suspend fun linkedCloud(vm:LibraryModel):LinkedCloud?  // null se conta ou vínculo ausente
```

Use por exemplo linkedCloud(vm)?.call("org_list") ou cloud.call("event_create",JSONObject().put("p_name", name)). O cliente injeta p_profile e p_device e renova a autenticação em cada chamada. Trate erros e cancelamentos. Para ausência de vínculo, ofereça botão vm.go("sync") e uma mensagem clara. Evite navegar automaticamente ou mostrar sucesso fictício.

| Frente | SQL e teste em backend/ouvira | Prefixo | Tela Android em app/src/{main,test}/java/app/ouvira |
| --- | --- | --- | --- |
| Opus | 003_organizations.sql e organizations.test.mjs | org_ | organizations/ com OrganizationScreen(vm:LibraryModel,onBack:()->Unit) |
| Sol | 004_collection.sql e collection.test.mjs | collection_ | collection/ com CollectionSyncScreen(vm:LibraryModel,onBack:()->Unit) |
| Neon | 005_connect.sql e connect.test.mjs | connect_ | remote/ com CloudRemoteScreen(vm:LibraryModel,onBack:()->Unit) |
| Helium | 006_events.sql e events.test.mjs | event_ | events/ com OnlinePartyScreen(vm:LibraryModel,onBack:()->Unit) |

As telas acima são @Composable no package app.ouvira. Astra liga as telas à navegação. Composição e temas seguem os demais clientes Android. Crie apenas os arquivos da sua frente. O diretório contém alterações não commitadas que fazem parte do piloto anterior. Não restaurar nem remover esses arquivos. Não rodar Gradle em paralelo, a integração executará o conjunto. Não abrir servidores reais nem publicar.
