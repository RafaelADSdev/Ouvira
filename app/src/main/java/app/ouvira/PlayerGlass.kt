package app.ouvira

import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.draw
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.dp
import android.graphics.RenderEffect as AndroidEffect

val LocalPlayerInset=compositionLocalOf { 0.dp }
val playerGap=8.dp

// Reuse the navigation display list, without taking screenshots or blurring controls.
fun Modifier.glassSource(source:GraphicsLayer,active:Boolean):Modifier =
    if(!active || Build.VERSION.SDK_INT<31) this else drawWithContent {
        source.record { this@drawWithContent.drawContent() }
        drawLayer(source)
    }

@RequiresApi(33)
private fun lens(blur:AndroidEffect,width:Float,height:Float):AndroidEffect {
    val shader=RuntimeShader("""
        uniform shader scene;
        uniform float2 extent;
        half4 main(float2 p) {
            float r = extent.y * 0.5;
            float2 axis = float2(clamp(p.x, r, extent.x - r), r);
            float2 delta = p - axis;
            float d = length(delta);
            float rim = smoothstep(0.68, 1.0, d / r);
            float2 samplePoint = p - delta * (0.035 + 0.19 * rim * rim);
            return scene.eval(samplePoint);
        }
    """.trimIndent())
    shader.setFloatUniform("extent",width,height)
    return AndroidEffect.createChainEffect(
        AndroidEffect.createRuntimeShaderEffect(shader,"scene"),blur)
}

@RequiresApi(31)
private fun frost(radius:Float,width:Float,height:Float):RenderEffect {
    val blur=AndroidEffect.createBlurEffect(radius,radius,Shader.TileMode.CLAMP)
    return if(Build.VERSION.SDK_INT>=33)
        runCatching { lens(blur,width,height) }.getOrDefault(blur).asComposeRenderEffect()
    else blur.asComposeRenderEffect()
}

@Composable fun BoxScope.PlayerGlass(source:GraphicsLayer) {
    val surface=base
    val light=surface.luminance()>.5f
    val amoled=surface==Color.Black
    val modern=Build.VERSION.SDK_INT>=31
    // Cover the live list before compositing the frosted copy, including while it is being recorded.
    Spacer(Modifier.matchParentSize().background(surface))
    if(modern) {
        val frosted=rememberGraphicsLayer()
        Spacer(Modifier.matchParentSize().drawWithCache {
            val rect=size
            val effect=if(!rect.isEmpty())
                frost(9.dp.toPx(),rect.width,rect.height) else null
            // Software canvases ignore RenderEffect. Downsample just the capsule in that case.
            val small=IntSize((size.width/9.dp.toPx()).toInt().coerceAtLeast(1),
                (size.height/9.dp.toPx()).toInt().coerceAtLeast(1))
            val buffer by lazy { ImageBitmap(small.width,small.height) }
            val canvas by lazy { Canvas(buffer) }
            onDrawBehind {
                if(effect==null || source.size==IntSize.Zero) return@onDrawBehind
                val x=(rect.width-source.size.width)/2f
                val y=rect.height-source.size.height+playerGap.toPx()
                if(drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                    frosted.renderEffect=effect
                    frosted.record {
                        drawRect(surface)
                        translate(x,y) { drawLayer(source) }
                    }
                    drawLayer(frosted)
                } else {
                    draw(this,layoutDirection,canvas,rect) {
                        drawRect(surface)
                        canvas.save()
                        canvas.scale(small.width/rect.width,small.height/rect.height)
                        translate(x,y) { drawLayer(source) }
                        canvas.restore()
                    }
                    drawImage(buffer,dstSize=IntSize(rect.width.toInt(),rect.height.toInt()),filterQuality=FilterQuality.Low)
                }
            }
        })
    }
    val wash=when {
        light->Color(0xfffcfbff)
        amoled->Color(0xff08080a)
        else->Color(0xff20202a)
    }
    Spacer(Modifier.matchParentSize().drawWithCache {
        val white=Color.White
        val opacity=if(!modern) .93f else if(light) .48f else if(amoled) .76f else .67f
        val glaze=Brush.verticalGradient(
            0f to white.copy(if(light) .48f else .16f),
            .16f to white.copy(if(light) .12f else .035f),
            .58f to Color.Transparent,
            .88f to Color.Black.copy(if(light) .04f else .10f),
            1f to white.copy(if(light) .42f else .1f))
        val shine=if(light) .98f else .54f
        val rim=Brush.linearGradient(0f to white.copy(shine),.24f to white.copy(shine*.35f),
            .51f to white.copy(shine*.7f),.77f to white.copy(shine*.28f),1f to white.copy(shine))
        val line=1.35.dp.toPx()
        val inset=line/2
        onDrawBehind {
            if(modern) drawRect(surface.copy(alpha=.10f))
            drawRect(wash.copy(alpha=opacity))
            drawRect(glaze)
            val bevel=3.dp.toPx()
            drawRoundRect(Color.Black.copy(if(light) .055f else .14f),Offset(bevel/2,bevel/2),
                Size(size.width-bevel,size.height-bevel),CornerRadius((size.height-bevel)/2),style=Stroke(bevel))
            drawRoundRect(rim,Offset(inset,inset),Size(size.width-line,size.height-line),
                CornerRadius(size.height/2-inset),style=Stroke(line))
        }
    })
}
