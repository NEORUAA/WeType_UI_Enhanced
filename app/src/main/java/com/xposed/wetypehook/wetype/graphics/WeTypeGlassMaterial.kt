package com.xposed.wetypehook.wetype.graphics

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import com.xposed.wetypehook.wetype.settings.WeTypeSettings
import kotlin.math.roundToInt

internal class WeTypeGlassMaterial(
    val dark: Boolean,
    tint: Int,
    blurStrength: Int,
    val density: Float
) {
    private val sigma = TINTED_SIGMA_DP * density *
        (blurStrength.coerceIn(0, 100) / WeTypeSettings.DEFAULT_BLUR_RADIUS.toFloat())
    val windowRadius = (sigma / WINDOW_SIGMA_SCALE).roundToInt()
    val previewRadius = ((sigma - 0.5f) / MASK_SIGMA_SCALE).coerceAtLeast(0f)
    val coating = if (windowRadius == 0) tint else tintedFaceFill(tint, dark)

    val fallbackTint: Int
        get() = if (windowRadius == 0) coating else ColorUtils.compositeColors(
            coating, if (dark) 0xA65C5C5C.toInt() else 0x66FFFFFF
        )

    val referenceColor: Int
        get() {
            val neutral = when {
                windowRadius == 0 -> 0xFF808080.toInt()
                dark -> 0xFF767676.toInt()
                else -> 0xFFB6B6B6.toInt()
            }
            return ColorUtils.compositeColors(coating, neutral)
        }

    fun applyWindowFilter(blur: Drawable): Boolean = runCatching {
        val type = blur.javaClass
        if (type.getMethod("getBlurVersion").invoke(null) != 2) return false
        val modes = if (dark) darkModes else lightModes
        type.getMethod("setBlendModes", modes.javaClass).invoke(blur, modes) == true
    }.getOrDefault(false)

    fun previewEffect(): RenderEffect? {
        if (previewRadius <= 0f || Build.VERSION.SDK_INT < 33) return null
        val face = (if (dark) darkFace else lightFace) ?: return null
        val blur = RenderEffect.createBlurEffect(previewRadius, previewRadius, Shader.TileMode.CLAMP)
        return RenderEffect.createChainEffect(face, blur)
    }

    private companion object {
        const val TINTED_SIGMA_DP = 16f
        const val WINDOW_SIGMA_SCALE = 0.43f
        const val MASK_SIGMA_SCALE = 0.57735f
        const val PLUS = 12
        const val DARKEN = 16
        const val SOFT_LIGHT = 21
        const val LUMINOSITY = 28

        @get:RequiresApi(33)
        val lightFace by lazy { createFace(false) }
        @get:RequiresApi(33)
        val darkFace by lazy { createFace(true) }

        @RequiresApi(33)
        fun createFace(dark: Boolean): RenderEffect? = runCatching {
            val shader = RuntimeShader(TINTED_FACE_SHADER)
            shader.setFloatUniform("dark", if (dark) 1f else 0f)
            RenderEffect.createRuntimeShaderEffect(shader, "content")
        }.getOrNull()

        val lightModes = arrayOf(
            intArrayOf(LUMINOSITY, 0x5E808080),
            intArrayOf(PLUS, 0x37FFFFFF)
        )
        val darkModes = arrayOf(
            intArrayOf(SOFT_LIGHT, 0xBBFFFFFF.toInt()),
            intArrayOf(DARKEN, 0xFFCFCFCF.toInt()),
            intArrayOf(LUMINOSITY, 0x883C3C3C.toInt())
        )
    }
}

private fun tintedFaceFill(tint: Int, dark: Boolean): Int {
    val opacity = tint ushr 24
    if (opacity >= 128) return tint
    val neutral = if (dark) 32 else 255
    fun channel(shift: Int): Int {
        val source = (tint ushr shift) and 255
        return (source * opacity + neutral * (128 - opacity) + 64) / 128
    }
    return (128 shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

private const val TINTED_FACE_SHADER = """
uniform shader content;
uniform float dark;
half4 main(float2 point) {
    float4 sampled = content.eval(point);
    float3 color = sampled.rgb / max(sampled.a, 0.00001);
    float luminance = dot(color, float3(.2126, .7152, .0722));
    float3 chroma = color - luminance;
    if (dark > .5) {
        float gain = clamp(1.0 - .65 * luminance, 0.0, 1.0);
        color = .125 + gain * (luminance + 1.3 * (1.0 + .3 * (1.0 - gain)) * chroma);
    } else {
        color = .4 + .63 * luminance + 1.2 * chroma;
    }
    return half4(clamp(color, 0.0, 1.0) * sampled.a, sampled.a);
}
"""
