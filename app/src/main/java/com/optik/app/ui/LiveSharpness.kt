package com.optik.app.ui

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi

/**
 * Sharpens the live picture on the graphics chip while the user looks and zooms (Android 13+).
 * The further the zoom, the stronger. The finished photo is sharpened separately by the AI.
 */
object LiveSharpness {

    const val SHADER = """
        uniform shader content;
        uniform float amount;
        uniform float radius;
        half4 main(float2 p) {
            half4 c = content.eval(p);
            half3 around = (content.eval(p + float2(radius, 0)).rgb + content.eval(p - float2(radius, 0)).rgb
                + content.eval(p + float2(0, radius)).rgb + content.eval(p - float2(0, radius)).rgb) * 0.25;
            float d = dot(c.rgb - around, half3(0.3, 0.59, 0.11));
            // small differences are noise and stay as they are; strong edges are limited
            d = sign(d) * clamp(abs(d) - 0.008, 0.0, 0.12);
            return half4(clamp(c.rgb + amount * d, 0.0, 1.0), c.a);
        }
    """

    fun amountFor(zoom: Float) = (0.8f + 0.35f * kotlin.math.ln(zoom.coerceAtLeast(1f))).coerceAtMost(2f)
    fun radiusFor(zoom: Float) = (1.5f + 0.5f * kotlin.math.ln(zoom.coerceAtLeast(1f))).coerceAtMost(3f)

    /** Returns false where the phone cannot do it; the picture then simply stays as the camera shows it. */
    fun apply(view: View, zoom: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return try {
            view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader(zoom), "content"))
            true
        } catch (_: Exception) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun shader(zoom: Float) = RuntimeShader(SHADER).apply {
        setFloatUniform("amount", amountFor(zoom))
        setFloatUniform("radius", radiusFor(zoom))
    }
}
