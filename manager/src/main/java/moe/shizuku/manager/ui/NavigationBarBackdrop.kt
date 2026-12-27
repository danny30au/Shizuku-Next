package moe.shizuku.manager.ui

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round

/**
 * Backdrop blur needs Android 12 and a hardware-accelerated view. The bar keeps its tint on
 * older Android versions and on software rendering. Android 13 adds RuntimeShader for edge
 * refraction. If the shader cannot be created or applied, the sample still uses plain blur.
 */
@Composable
internal fun rememberNavigationBarBackdrop(): NavigationBarBackdrop? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !LocalView.current.isHardwareAccelerated) {
        return null
    }

    val pager = rememberGraphicsLayer()
    val sample = rememberGraphicsLayer()
    return remember(pager, sample) { NavigationBarBackdrop(pager, sample) }
}

internal class NavigationBarBackdrop(
    private val pager: GraphicsLayer,
    private val sample: GraphicsLayer
) {
    private var pagerOrigin by mutableStateOf<Offset?>(null)
    private var barOrigin by mutableStateOf<Offset?>(null)
    private val refraction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { GlassRefraction() }.getOrNull()
    } else {
        null
    }

    private var fallbackBlurRadius = Float.NaN
    private var fallbackBlur: BlurEffect? = null

    private fun blurEffect(radius: Float): BlurEffect {
        val cached = fallbackBlur
        if (cached != null && radius == fallbackBlurRadius) return cached
        return BlurEffect(radius, radius, TileMode.Clamp).also {
            fallbackBlurRadius = radius
            fallbackBlur = it
        }
    }

    fun source(): Modifier = Modifier
        .onGloballyPositioned { pagerOrigin = it.positionInRoot() }
        .drawWithContent {
            if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                // The old bar used a gradient because blurring the scrolling page would redraw
                // it in an offscreen buffer and blur it every frame. Reuse the pager's display
                // list here so only the cropped sample needs an offscreen buffer and blur.
                pager.record { this@drawWithContent.drawContent() }
                drawLayer(pager)
            } else {
                drawContent()
            }
        }

    private var lastAppliedEffect: RenderEffect? = null

    fun sample(background: Color): Modifier = Modifier
        .onGloballyPositioned { barOrigin = it.positionInRoot() }
        .drawWithCache {
            val origin = pagerOrigin
            val target = barOrigin
            val radius = 8.dp.toPx()
            val margin = 16.dp.roundToPx()
            val marginPx = margin.toFloat()
            if (origin != null && target != null) {
                val offset = (origin - target).round()
                sample.clip = true
                val bufferSize = IntSize(size.width.toInt() + 2 * margin, size.height.toInt() + 2 * margin)
                val nextEffect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    refraction?.effect(bufferSize, size.height / 2f, radius)
                } else {
                    null
                } ?: blurEffect(radius)
                if (nextEffect != lastAppliedEffect) {
                    sample.renderEffect = nextEffect
                    lastAppliedEffect = nextEffect
                }
                sample.record(
                    density = this,
                    layoutDirection = layoutDirection,
                    size = bufferSize
                ) {
                    // Leave room for the blur kernel outside the visible pill.
                    drawRect(background)
                    translate(offset.x + marginPx, offset.y + marginPx) {
                        drawLayer(pager)
                    }
                }
            }
            onDrawBehind {
                if (origin != null && target != null &&
                    drawContext.canvas.nativeCanvas.isHardwareAccelerated
                ) {
                    translate(-marginPx, -marginPx) { drawLayer(sample) }
                }
            }
        }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class GlassRefraction {
    private val shader = RuntimeShader(
        """
        uniform shader backdrop;
        uniform float2 extent;
        uniform float radius;
        uniform float edgeWidth;
        uniform float displacement;

        half4 main(float2 position) {
            float2 point = position - extent * 0.5;
            float axis = max(0.0, (extent.x - extent.y) * 0.5);
            float2 radial = point - float2(clamp(point.x, -axis, axis), 0.0);
            float distance = length(radial);
            float rim = 1.0 - smoothstep(0.0, edgeWidth, radius - distance);
            float2 shift = radial / max(distance, 1.0) * rim * displacement;
            return backdrop.eval(position - shift);
        }
        """.trimIndent()
    )

    private var lastBuffer = IntSize.Zero
    private var lastRadius = Float.NaN
    private var lastBlur = Float.NaN
    private var lastFrostedBlur = Float.NaN
    private var lastFrostedEffect: AndroidRenderEffect? = null
    private var lastEffect: RenderEffect? = null

    fun effect(buffer: IntSize, radius: Float, blur: Float): RenderEffect? {
        val cached = lastEffect
        if (cached != null && buffer == lastBuffer && radius == lastRadius && blur == lastBlur) {
            return cached
        }
        return runCatching {
            // The rounded edge bends the backdrop while the center stays readable.
            shader.setFloatUniform("extent", buffer.width.toFloat(), buffer.height.toFloat())
            shader.setFloatUniform("radius", radius)
            shader.setFloatUniform("edgeWidth", blur)
            shader.setFloatUniform("displacement", blur * 0.65f)
            val frosted = lastFrostedEffect?.takeIf { blur == lastFrostedBlur }
                ?: AndroidRenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP).also {
                    lastFrostedBlur = blur
                    lastFrostedEffect = it
                }
            val curved = AndroidRenderEffect.createRuntimeShaderEffect(shader, "backdrop")
            AndroidRenderEffect.createChainEffect(curved, frosted).asComposeRenderEffect()
        }.getOrNull()?.also {
            lastBuffer = buffer
            lastRadius = radius
            lastBlur = blur
            lastEffect = it
        }
    }
}
