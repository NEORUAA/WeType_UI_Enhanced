package com.xposed.wetypehook.wetype.graphics

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RuntimeShader
import android.graphics.RuntimeXfermode
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class WeTypeGlassHighlight(
    private var material: WeTypeGlassMaterial,
    private var corners: WeTypeCornerRadii,
    private var intensity: Int,
    localBackdrop: Boolean = false
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blendLocalPixels = localBackdrop && Build.VERSION.SDK_INT >= 36 && runCatching {
        paint.xfermode = RuntimeXfermode(GLASS_LIGHT_BLENDER)
    }.isSuccess
    private val fallback = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private var outline: Path? = null

    fun updateStyle(material: WeTypeGlassMaterial, corners: WeTypeCornerRadii, intensity: Int) {
        if (material === this.material && corners == this.corners && intensity == this.intensity) return
        if (corners != this.corners || material.density != this.material.density || intensity != this.intensity) {
            outline = null
        }
        this.material = material
        this.corners = corners
        this.intensity = intensity
        configure()
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        outline = null
        configure()
    }

    private fun configure() {
        if (bounds.isEmpty || intensity <= 0) return
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        if (Build.VERSION.SDK_INT >= 33) {
            paint.shader = runCatching {
                val limit = minOf(width, height) * .5f
                val program = if (blendLocalPixels) GLASS_LIGHT_MASK else GLASS_LIGHT_OVERLAY
                ((paint.shader as? RuntimeShader) ?: RuntimeShader(program)).apply {
                    setFloatUniform("extent", width * .5f, height * .5f)
                    setFloatUniform("radii", corners.topLeft.coerceIn(0f, limit), corners.topRight.coerceIn(0f, limit),
                        corners.bottomRight.coerceIn(0f, limit), corners.bottomLeft.coerceIn(0f, limit))
                    setFloatUniform("density", material.density)
                    setFloatUniform("shadowProfile", GLASS_SHADOW_RADIUS_DP * material.density,
                        GLASS_SHADOW_OFFSET_DP * material.density, .6f * .3f)
                    setFloatUniform("strength", intensity / 100f)
                    setFloatUniform("sideThreshold", if (material.dark) .258819f else -.275637f)
                    if (!blendLocalPixels) {
                        val reference = material.referenceColor
                        setFloatUniform("face", Color.red(reference) / 255f, Color.green(reference) / 255f,
                            Color.blue(reference) / 255f)
                    }
                }
            }.getOrNull()
        }
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty || intensity <= 0 || paint.alpha == 0) return
        val saved = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        if (paint.shader != null && canvas.isHardwareAccelerated) {
            val outset = glassLightingOutset(material.density).toFloat()
            val center = ceil(maxOf(corners.maxRadius() * 1.53f, 36f * material.density))
            if (width > center * 2f && height > center * 2f) {
                canvas.clipOutRect(center, center, width - center, height - center)
            }
            canvas.drawRect(-outset, -outset, width + outset, height + outset, paint)
        } else {
            val path = outline ?: createWeTypeContinuousRoundedPath(width, height, corners).also {
                outline = it
                fallback.shader = LinearGradient(0f, 0f, 0f, height,
                    intArrayOf(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, Color.WHITE),
                    floatArrayOf(0f, .18f, .82f, 1f), Shader.TileMode.CLAMP)
                val radius = (GLASS_SHADOW_RADIUS_DP * material.density * .70710678f - .5f) / .57735f
                val alpha = (255f * .6f * .3f * intensity / 100f).roundToInt().coerceIn(0, 255)
                shadow.setShadowLayer(radius, 0f, GLASS_SHADOW_OFFSET_DP * material.density,
                    Color.argb(alpha, 0, 0, 0))
            }
            val outside = canvas.save()
            canvas.clipOutPath(path)
            shadow.alpha = paint.alpha
            canvas.drawPath(path, shadow)
            canvas.restoreToCount(outside)
            canvas.clipPath(path)
            val peak = paint.alpha * intensity / 100f * if (material.dark) .16f else .5f
            fallback.strokeWidth = material.density * 2f
            fallback.alpha = peak.roundToInt().coerceIn(0, 255)
            canvas.drawPath(path, fallback)
            fallback.strokeWidth = material.density * 8f
            fallback.alpha = (peak * .14f).roundToInt().coerceIn(0, 255)
            canvas.drawPath(path, fallback)
        }
        canvas.restoreToCount(saved)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun getAlpha(): Int = paint.alpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        fallback.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

private const val GLASS_LIGHT_FIELD = """
uniform float2 extent;
uniform float4 radii;
uniform float density;
uniform float3 shadowProfile;
uniform float strength;
uniform float sideThreshold;

float3 boundary(float2 point) {
    float2 edge = abs(point) - extent;
    float radius = point.y < 0.0 ? (point.x < 0.0 ? radii.x : radii.y)
                               : (point.x < 0.0 ? radii.w : radii.z);
    float expanded = radius * 1.52866495;
    if (radius <= .001 || min(edge.x, edge.y) <= -expanded) {
        return edge.x > edge.y ? float3(edge.x, 1.0, 0.0) : float3(edge.y, 0.0, 1.0);
    }
    float2 curvature = clamp(2.89155704 * (1.0 - extent / expanded), 0.0, 1.0);
    float2 circle = edge + mix(expanded, radius, max(curvature.x, curvature.y));
    float2 normal = max(circle, 0.0);
    normal = length(normal) > .00001 ? normalize(normal) :
        (circle.x > circle.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
    float2 corner = (edge + expanded) / expanded;
    float ratio = min(corner.x, corner.y) / max(max(corner.x, corner.y), .00001);
    float radial = length(corner);
    float polynomial = ((((-.926054 * ratio + 3.15601) * ratio - 3.64122) * ratio
        + 1.26803) * ratio + .268531) * ratio * ratio;
    float curved = radial - 1.0 / (1.0 - polynomial * min(radial, 1.0));
    float circular = .654165566 * (length(max(1.52866495 * corner - .528665, 0.0)) - 1.0);
    float weight = clamp((corner.y > corner.x ? 1.0 : -1.0) * (ratio - 1.0) + .5, 0.0, 1.0);
    float distance = min(max(circle.x, circle.y), 0.0)
        + expanded * mix(curved, circular, mix(curvature.x, curvature.y, weight));
    return float3(distance, normal);
}

float tail(float value) {
    float bounded = clamp(value, -2.0, 2.0);
    float square = bounded * bounded;
    return (((.00295448 * square - .03445430) * square + .168213) * square - .560546) * bounded + .5;
}
float strip(float depth, float width, float curvature, float aa) {
    float offset = clamp(depth / width, 0.0, 1.0);
    float profile = offset < 1.0 ? 1.0 - curvature * offset : 0.0;
    return profile * clamp(depth / aa + .5, 0.0, 1.0) * clamp((width - depth) / aa + .5, 0.0, 1.0);
}
float angular(float alignment, float threshold) {
    return clamp((alignment - threshold) / (1.0 - threshold), 0.0, 1.0);
}
float biasCoverage(float coverage, float amount) {
    return coverage / (1.0 + amount * (1.0 - coverage));
}
float3 lighting(float2 position) {
    float2 point = position - extent;
    float3 field = boundary(point);
    float depth = -field.x;
    if (depth > 36.0 * density) return float3(0.0);
    float aa = max(field.y + field.z, .0001);
    float coverage = clamp(.5 + depth / aa, 0.0, 1.0);
    float shifted = boundary(point - float2(0.0, shadowProfile.y)).x;
    float shadow = shadowProfile.z * clamp(.5 - depth, 0.0, 1.0)
        * clamp(tail(shifted / shadowProfile.x), 0.0, 1.0);
    float ring = .06 * coverage * clamp(tail(shifted * .14142136 / density)
        - tail((shifted / density + 4.0) * .14142136), 0.0, 1.0);
    float rim = (1.0 - coverage) * clamp((.53333333 * density + depth) / aa + .5, 0.0, 1.0);
    float side = biasCoverage(rim * angular(field.y, sideThreshold), .5)
        + biasCoverage(rim * angular(-field.y, sideThreshold), .5);
    float shade = 1.0 - (1.0 - ring * strength) * (1.0 - shadow * strength);
    float direct = strip(depth, density, .75, aa) * angular(field.z, .17364818);
    float diffuse = strip(depth, 8.0 * density, 1.0, aa) * angular(field.z, .61566148);
    float highlight = (direct + biasCoverage(diffuse, 11.33333333)) * strength;
    return float3(shade, side * strength, highlight);
}
"""

private const val GLASS_LIGHT_TRANSFER = """
float3 illuminate(float3 face, float3 masks) {
    float3 base = face * (1.0 - masks.x);
    base *= 1.0 - .3 * masks.y * (3.0 - 2.0 * base);
    float3 light = float3(dot(base, float3(1.1202, -.1894, -.0190)),
        dot(base, float3(-.0563, .9871, -.0191)), dot(base, float3(-.0563, -.1893, 1.1574))) + .1471;
    return mix(base, clamp(light, -.75, 1.2), masks.z);
}
"""

private const val GLASS_LIGHT_MASK = GLASS_LIGHT_FIELD + """
half4 main(float2 position) {
    return half4(lighting(position) * float3(1.0, .5, .25), 1.0);
}
"""

private const val GLASS_LIGHT_BLENDER = GLASS_LIGHT_TRANSFER + """
half4 main(half4 source, half4 destination) {
    float3 masks = float3(source.rgb) * float3(1.0, 2.0, 4.0);
    float3 face = float3(destination.rgb) / max(float(destination.a), .00001);
    return half4(illuminate(face, masks) * float(destination.a), destination.a);
}
"""

private const val GLASS_LIGHT_OVERLAY = GLASS_LIGHT_FIELD + GLASS_LIGHT_TRANSFER + """
uniform float3 face;
half4 main(float2 position) {
    float3 masks = lighting(position);
    if (masks.y <= .000001 && masks.z <= .000001) return half4(0.0, 0.0, 0.0, masks.x);
    float3 result = clamp(illuminate(face, masks), 0.0, 1.0);
    float3 ratio = max((result - face) / max(1.0 - face, .00001), (face - result) / max(face, .00001));
    float alpha = clamp(max(ratio.r, max(ratio.g, ratio.b)), 0.0, 1.0);
    return half4(clamp(result - face * (1.0 - alpha), 0.0, alpha), alpha);
}
"""
