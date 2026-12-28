package app.ouvira

import android.content.ComponentName
import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.*
import androidx.glance.action.*
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.*
import androidx.glance.layout.*
import androidx.glance.text.*
import androidx.glance.unit.ColorProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.*
import kotlinx.coroutines.guava.await

class OuviraWidgetReceiver:GlanceAppWidgetReceiver(){ override val glanceAppWidget=OuviraWidget() }
val controlKey=ActionParameters.Key<String>("command")
fun Context.controllerFuture()=MediaController.Builder(this,
    SessionToken(this,ComponentName(this,MusicService::class.java))).buildAsync()

class ControlAction:ActionCallback {
    override suspend fun onAction(context:Context,glanceId:GlanceId,parameters:ActionParameters) {
        withContext(Dispatchers.Main){
            val controller=context.controllerFuture().await()
            try {
                when(parameters[controlKey]){
                    "next" -> controller.seekToNextMediaItem()
                    "back" -> controller.seekToPrevious()
                    else -> if(controller.playWhenReady) controller.pause() else {
                        controller.prepare();controller.play()
                    }
                }
            } finally { controller.release() }
        }
    }
}
class OuviraWidget:GlanceAppWidget() {
    override val sizeMode=SizeMode.Exact
    override suspend fun provideGlance(context:Context,id:GlanceId){
        val app=context.applicationContext as Ouvira
        val dark=app.readOptions().widgetDark
        val q=app.dao.checkpoint()
        val current=app.playback.current.value.ifEmpty { q?.ids?.getOrNull(q.current).orEmpty() }
        val song=app.library.value.byId[current] ?: app.dao.find(current)?.takeIf { app.permits(it) }
        val playing=app.playback.playing.value
        val image=withContext(Dispatchers.IO) {
            song?.art?.takeIf { it.isNotEmpty() }?.let { BitmapFactory.decodeFile(it,BitmapFactory.Options().apply { inSampleSize=4 }) }
        }
        provideContent {
            val large=LocalSize.current.width>=268.dp
            val ink=ColorProvider(if(dark) Color.White else Color(0xff21163e))
            val accent=ColorProvider(if(dark) Color(0xffcbbcff) else Color(0xff54339a))
            Row(GlanceModifier.fillMaxSize().background(if(dark) Color(0xff28233b) else Color(0xffeee8ff))
                .cornerRadius(24.dp).padding(horizontal=10.dp),verticalAlignment=Alignment.CenterVertically) {
                if(large) Image(image?.let { ImageProvider(it) } ?: ImageProvider(R.drawable.mark),"Ouvira",
                    GlanceModifier.size(40.dp).cornerRadius(10.dp).clickable(actionStartActivity<MainActivity>()))
                Column(GlanceModifier.defaultWeight().padding(horizontal=6.dp).clickable(actionStartActivity<MainActivity>())) {
                    Text(song?.title ?: "Ouvira",style=TextStyle(color=ink,fontSize=15.sp,fontWeight=FontWeight.Bold), maxLines=1)
                    Text(song?.artist ?: "Abrir biblioteca",style=TextStyle(color=accent,fontSize=12.sp),maxLines=1)
                }
                if(song!=null) {
                    if(large) WidgetButton(android.R.drawable.ic_media_previous,"Anterior","back",ink)
                    WidgetButton(if(playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                        if(playing) "Pausar" else "Reproduzir","play",accent)
                    WidgetButton(android.R.drawable.ic_media_next,"Próxima","next",ink)
                }
            }
        }
    }
}
@androidx.compose.runtime.Composable
private fun WidgetButton(icon:Int,label:String,action:String,color:ColorProvider){
    Image(ImageProvider(icon),label,GlanceModifier.size(42.dp).clickable(
        actionRunCallback<ControlAction>(actionParametersOf(controlKey to action))).padding(9.dp),colorFilter=ColorFilter.tint(color))
}
