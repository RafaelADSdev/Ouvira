package app.ouvira

import android.content.Intent
import android.graphics.*
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.File

internal fun replayCard(app:Ouvira,r:Report,title:String,tint:Int):Bitmap {
    val bitmap=Bitmap.createBitmap(1080,1920,Bitmap.Config.ARGB_8888)
    val canvas=Canvas(bitmap)
    val paint=TextPaint(Paint.ANTI_ALIAS_FLAG)
    paint.shader=LinearGradient(0f,0f,1080f,1920f,0xff100e20.toInt(),tint,Shader.TileMode.CLAMP)
    canvas.drawPaint(paint)
    paint.shader=null
    val font=app.resources.getFont(R.font.manrope)
    fun line(text:String,y:Float,size:Float,sub:Boolean=false){
        paint.typeface=if(sub)font else Typeface.create(font,Typeface.BOLD)
        paint.color=if(sub)0xffded8ff.toInt() else Color.WHITE
        paint.textAlign=Paint.Align.CENTER
        paint.textSize=size
        val label=TextUtils.ellipsize(text,paint,930f,TextUtils.TruncateAt.END).toString()
        canvas.drawText(label,540f,y,paint)
    }
    line("O U V I R A    /    R E P L A Y",150f,40f,true)
    line(title,270f,80f)
    val art=r.tracks.firstOrNull()?.song?.art
    val cover=if(art.isNullOrBlank())null else BitmapFactory.decodeFile(art)
    if(cover!=null){
        canvas.save()
        canvas.clipPath(Path().apply {addCircle(540f,575f,224f,Path.Direction.CW)})
        val side=minOf(cover.width,cover.height)
        val x=(cover.width-side)/2
        val y=(cover.height-side)/2
        canvas.drawBitmap(cover,Rect(x,y,x+side,y+side),Rect(316,351,764,799),null)
        canvas.restore()
        cover.recycle()
    } else {
        paint.strokeCap=Paint.Cap.ROUND
        paint.strokeWidth=22f
        r.hours.forEachIndexed { i,ms->
            canvas.save()
            canvas.rotate(i*15f,540f,575f)
            canvas.drawLine(540f,455f,540f,430f-90f*ms/r.hours.max().coerceAtLeast(1),paint)
            canvas.restore()
        }
        line(r.clock,594f,48f)
    }
    line(durationLabel(r.total),965f,96f)
    line("de música",1036f,46f,true)
    listOf("ARTISTA" to r.artists,"FAIXA" to r.tracks,"ÁLBUM" to r.albums).forEachIndexed { i,(name,list)->
        line(name,1170f+170*i,34f,true)
        line(list.firstOrNull()?.name ?: "Fora da biblioteca",1245f+170*i,58f)
    }
    line("Pico às ${r.clock}    •    ${streakLabel(r.record)}",1780f,42f,true)
    return bitmap
}

suspend fun shareReplay(app:Ouvira,r:Report,title:String,tint:Int){
    val uri=withContext(Dispatchers.IO){
        val dir=File(app.cacheDir,"replay").apply {mkdirs()}
        dir.listFiles()?.filter {it.lastModified()<System.currentTimeMillis()-86400000}?.forEach {it.delete()}
        val file=File.createTempFile("Ouvira-", ".png",dir)
        val image=replayCard(app,r,title,tint)
        try { file.outputStream().use {check(image.compress(Bitmap.CompressFormat.PNG,100,it))} }
        finally {image.recycle()}
        FileProvider.getUriForFile(app,"app.ouvira.covers",file)
    }
    val send=Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM,uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    app.startActivity(Intent.createChooser(send,"Compartilhar Replay").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
