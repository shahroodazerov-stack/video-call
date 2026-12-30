package com.aether.core.designsystem.spatial

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.NoiseTexture
import kotlin.math.max

/**
 * Verified AGSL shader sources for the «آتلیه فیروزه و بلور» spatial material system (API 33+).
 * Every declared uniform is actively bound and contributes to the rendered optical response.
 */
object SpatialShaderSources {

    /**
     * Refractive hand-cut turquoise/accent crystal with directional specular bevel driven by `uLight`,
     * curved inner Fresnel edge, subtle caustic luminance falloff, and gentle sheen.
     */
    const val OPTICAL_CRYSTAL_AGSL: String =
        "uniform float2 uResolution;\n" +
            "uniform float2 uLight;\n" +
            "layout(color) uniform half4 uColorStart;\n" +
            "layout(color) uniform half4 uColorEnd;\n" +
            "layout(color) uniform half4 uSpecular;\n" +
            "layout(color) uniform half4 uCaustic;\n" +
            "\n" +
            "half4 main(float2 fragCoord) {\n" +
            "    float2 res = max(uResolution, float2(1.0, 1.0));\n" +
            "    float2 uv = fragCoord / res;\n" +
            "    float2 p = uv * 2.0 - float2(1.0, 1.0);\n" +
            "    float lightLen = length(uLight);\n" +
            "    float2 lightDir = lightLen > 0.001 ? uLight / lightLen : float2(-0.537, -0.844);\n" +
            "    float gradT = clamp(0.5 - dot(p, lightDir) * 0.48, 0.0, 1.0);\n" +
            "    float minDim = min(res.x, res.y);\n" +
            "    float2 aspect = res / max(minDim, 1.0);\n" +
            "    float2 specCenter = float2(0.5, 0.5) + uLight * 0.36;\n" +
            "    float2 causticCenter = float2(0.5, 0.5) - uLight * 0.34;\n" +
            "    float specDist = length((uv - specCenter) * aspect);\n" +
            "    float causticDist = length((uv - causticCenter) * aspect);\n" +
            "    float specCore = exp(-specDist * specDist * 2.6) * 0.24;\n" +
            "    float specVelvet = exp(-specDist * specDist * 0.75) * 0.11;\n" +
            "    float causticWave = 0.5 + 0.5 * sin(uv.x * 4.5 - uv.y * 3.8 + uLight.x * 2.2 - uLight.y * 1.8);\n" +
            "    float caustic = exp(-causticDist * causticDist * 1.65) * (0.14 + 0.06 * causticWave);\n" +
            "    float2 edgeDist = min(uv, float2(1.0, 1.0) - uv);\n" +
            "    float borderProx = 1.0 - smoothstep(0.0, 0.22, min(edgeDist.x, edgeDist.y));\n" +
            "    float2 edgeNormal = p / max(length(p), 0.001);\n" +
            "    float bevelLit = clamp(dot(edgeNormal, lightDir) * 0.5 + 0.5, 0.0, 1.0);\n" +
            "    float fresnel = pow(max(borderProx, 0.0001), 2.1);\n" +
            "    float topBevel = fresnel * bevelLit * 0.28;\n" +
            "    float innerRim = fresnel * (1.0 - bevelLit) * 0.14;\n" +
            "    float dither = (fract(sin(dot(fragCoord, float2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;\n" +
            "    float4 startC = float4(uColorStart);\n" +
            "    float4 endC = float4(uColorEnd);\n" +
            "    float4 specC = float4(uSpecular);\n" +
            "    float4 caustC = float4(uCaustic);\n" +
            "    float4 base = mix(startC, endC, gradT);\n" +
            "    float3 rgb = base.rgb;\n" +
            "    rgb = mix(rgb, caustC.rgb, clamp((caustic + innerRim) * caustC.a, 0.0, 0.42));\n" +
            "    rgb += specC.rgb * ((specCore + specVelvet + topBevel) * specC.a);\n" +
            "    rgb += float3(dither, dither, dither);\n" +
            "    float alpha = clamp(base.a, 0.0, 1.0);\n" +
            "    float3 premul = clamp(rgb, 0.0, 1.0) * alpha;\n" +
            "    return half4(half3(premul), half(alpha));\n" +
            "}\n"

    /**
     * Matte smoked volcanic basalt / porcelain ceramic with ultra-fine mineral micro-grain and
     * directional light-catching chamfered bevel driven by `uLight`.
     */
    const val CARVED_CERAMIC_AGSL: String =
        "uniform float2 uResolution;\n" +
            "uniform float2 uLight;\n" +
            "layout(color) uniform half4 uSurface;\n" +
            "layout(color) uniform half4 uElevated;\n" +
            "layout(color) uniform half4 uBevelLight;\n" +
            "layout(color) uniform half4 uBevelShadow;\n" +
            "\n" +
            "half4 main(float2 fragCoord) {\n" +
            "    float2 res = max(uResolution, float2(1.0, 1.0));\n" +
            "    float2 uv = fragCoord / res;\n" +
            "    float2 p = uv * 2.0 - float2(1.0, 1.0);\n" +
            "    float lightLen = length(uLight);\n" +
            "    float2 lightDir = lightLen > 0.001 ? uLight / lightLen : float2(-0.537, -0.844);\n" +
            "    float shadeT = clamp(0.5 + dot(p, lightDir) * 0.42, 0.0, 1.0);\n" +
            "    float2 cell = floor(fragCoord);\n" +
            "    float h1 = fract(sin(dot(cell, float2(127.1, 311.7))) * 43758.5453);\n" +
            "    float h2 = fract(sin(dot(cell * 0.5, float2(269.5, 183.3))) * 19437.2187);\n" +
            "    float grain = ((h1 * 0.65 + h2 * 0.35) - 0.5) * 0.022;\n" +
            "    float edgePx = min(min(fragCoord.x, res.x - fragCoord.x), min(fragCoord.y, res.y - fragCoord.y));\n" +
            "    float bevelMask = 1.0 - smoothstep(0.0, 5.0, edgePx);\n" +
            "    float2 edgeNormal = p / max(length(p), 0.001);\n" +
            "    float align = dot(edgeNormal, lightDir);\n" +
            "    float litEdge = clamp(align, 0.0, 1.0) * bevelMask;\n" +
            "    float darkEdge = clamp(-align, 0.0, 1.0) * bevelMask;\n" +
            "    float2 specCenter = float2(0.5, 0.5) + uLight * 0.38;\n" +
            "    float sheenDist = length(uv - specCenter);\n" +
            "    float matteSheen = exp(-sheenDist * sheenDist * 2.2) * 0.06;\n" +
            "    float4 surfC = float4(uSurface);\n" +
            "    float4 elevC = float4(uElevated);\n" +
            "    float4 bLightC = float4(uBevelLight);\n" +
            "    float4 bShadowC = float4(uBevelShadow);\n" +
            "    float4 base = mix(surfC, elevC, shadeT);\n" +
            "    float3 rgb = base.rgb + float3(grain, grain, grain);\n" +
            "    rgb += bLightC.rgb * ((litEdge * 0.32 + matteSheen) * bLightC.a);\n" +
            "    rgb = mix(rgb, bShadowC.rgb, clamp(darkEdge * 0.35 * bShadowC.a, 0.0, 0.45));\n" +
            "    float alpha = clamp(base.a, 0.0, 1.0);\n" +
            "    float3 premul = clamp(rgb, 0.0, 1.0) * alpha;\n" +
            "    return half4(half3(premul), half(alpha));\n" +
            "}\n"

    /**
     * Concentric translucent optical-glass and Nishapur turquoise-gold 3D acoustic sphere with serene
     * harmonic wave ripples driven by `uTime` and `uLevel`.
     */
    const val ACOUSTIC_SCULPTURE_AGSL: String =
        "uniform float2 uResolution;\n" +
            "uniform float uTime;\n" +
            "uniform float uLevel;\n" +
            "uniform float2 uLight;\n" +
            "layout(color) uniform half4 uTurquoise;\n" +
            "layout(color) uniform half4 uGold;\n" +
            "layout(color) uniform half4 uDeepGlass;\n" +
            "\n" +
            "half4 main(float2 fragCoord) {\n" +
            "    float2 res = max(uResolution, float2(1.0, 1.0));\n" +
            "    float minDim = min(res.x, res.y);\n" +
            "    float2 p = (fragCoord - res * 0.5) / max(minDim * 0.5, 1.0);\n" +
            "    float r = length(p);\n" +
            "    float lvl = clamp(uLevel, 0.0, 1.0);\n" +
            "    float sphereR = 0.72 + lvl * 0.055;\n" +
            "    float sphereMask = 1.0 - smoothstep(sphereR - 0.025, sphereR + 0.015, r);\n" +
            "    float2 sp = p / max(sphereR, 0.001);\n" +
            "    float r2 = dot(sp, sp);\n" +
            "    float nz = sqrt(max(1.0 - r2, 0.0001));\n" +
            "    float3 normal = float3(sp.x, sp.y, nz);\n" +
            "    float3 lightRaw = float3(uLight.x * 0.85, uLight.y * 0.85, 0.85);\n" +
            "    float3 lightVec = lightRaw / max(length(lightRaw), 0.001);\n" +
            "    float ndl = clamp(dot(normal, lightVec), 0.0, 1.0);\n" +
            "    float fresnel = pow(max(1.0 - nz, 0.0001), 2.6);\n" +
            "    float wave1 = 0.5 + 0.5 * sin(r * 18.0 - uTime * 2.2 + sp.x * 1.4);\n" +
            "    float wave2 = 0.5 + 0.5 * sin(r * 29.0 - uTime * 3.1 - sp.y * 1.8);\n" +
            "    float radialFade = smoothstep(0.05, 0.85, r / max(sphereR, 0.001));\n" +
            "    float ripple = (wave1 * 0.62 + wave2 * 0.38) * (0.28 + lvl * 0.42) * radialFade;\n" +
            "    float d1 = (r - (0.34 + 0.03 * sin(uTime * 1.4) + lvl * 0.035)) * 18.0;\n" +
            "    float d2 = (r - (0.54 + 0.025 * cos(uTime * 1.1) + lvl * 0.045)) * 16.0;\n" +
            "    float d3 = (r - (0.76 + 0.02 * sin(uTime * 0.85) + lvl * 0.05)) * 14.0;\n" +
            "    float ring1 = exp(-d1 * d1);\n" +
            "    float ring2 = exp(-d2 * d2);\n" +
            "    float ring3 = exp(-d3 * d3);\n" +
            "    float coreGlow = exp(-r * r * (5.2 - lvl * 1.4)) * (0.55 + lvl * 0.32);\n" +
            "    float3 halfRaw = lightVec + float3(0.0, 0.0, 1.0);\n" +
            "    float3 halfVec = halfRaw / max(length(halfRaw), 0.001);\n" +
            "    float spec = pow(max(dot(normal, halfVec), 0.0001), 26.0) * 0.62;\n" +
            "    float outerFade = 1.0 - smoothstep(0.75, 0.99, r);\n" +
            "    float ringFade = 1.0 - smoothstep(0.84, 0.98, r);\n" +
            "    float outerAura = exp(-r * r * 2.6) * outerFade * (0.24 + lvl * 0.16);\n" +
            "    float3 turq = float3(uTurquoise.rgb);\n" +
            "    float3 gold = float3(uGold.rgb);\n" +
            "    float3 deep = float3(uDeepGlass.rgb);\n" +
            "    float3 body = mix(deep, turq, clamp(0.24 + ndl * 0.36 + ripple * 0.45 + coreGlow * 0.52, 0.0, 1.0));\n" +
            "    body += turq * (fresnel * 0.38);\n" +
            "    body += gold * ((ring1 * 0.22 + ring2 * 0.26 + fresnel * ndl * 0.28) * (0.75 + lvl * 0.25));\n" +
            "    body += mix(float3(1.0, 0.98, 0.94), gold, 0.35) * spec;\n" +
            "    float3 halo = mix(deep, turq, 0.65) * outerAura + gold * (ring3 * 0.34 * ringFade);\n" +
            "    float alpha = clamp(sphereMask * 0.92 + outerAura * 0.72 + ring3 * 0.32 * ringFade, 0.0, 1.0);\n" +
            "    float3 rgb = mix(halo, body, sphereMask) + gold * (ring3 * 0.28 * (1.0 - sphereMask) * ringFade);\n" +
            "    float3 premul = clamp(rgb, 0.0, 1.0) * alpha;\n" +
            "    return half4(half3(premul), half(alpha));\n" +
            "}\n"
}

/**
 * Renders a hand-cut refractive optical-crystal surface (Nishapur turquoise or accent gemstone):
 * - Under-surface caustic shadow/glow shifted opposite [light] (skipped when [eco] is true).
 * - Clipped crystalline body using [SpatialShaderSources.OPTICAL_CRYSTAL_AGSL] on API 33+ when
 *   `light.shadersEnabled && !eco`, or a multi-layer specular + caustic Compose Canvas fallback.
 * - Crisp directional 1dp–1.25dp specular top bevel highlight, inner Fresnel rim, and optional [highContrastBorder].
 */
fun Modifier.opticalCrystalSurface(
    shape: Shape,
    startColor: Color,
    endColor: Color,
    specularColor: Color,
    causticColor: Color,
    light: SpatialLightState = SpatialLightState.StudioDefault,
    eco: Boolean = false,
    highContrastBorder: Color? = null,
    elevationGlowAlpha: Float = 0.28f,
): Modifier = this then OpticalCrystalElement(
    shape = shape,
    startColor = startColor,
    endColor = endColor,
    specularColor = specularColor,
    causticColor = causticColor,
    light = light,
    eco = eco,
    highContrastBorder = highContrastBorder,
    elevationGlowAlpha = elevationGlowAlpha,
)

/**
 * Renders a matte carved volcanic-basalt or alabaster ceramic surface:
 * - Subtle directional depth gradient aligned with [light] using [SpatialShaderSources.CARVED_CERAMIC_AGSL]
 *   on API 33+ when `light.shadersEnabled && !eco`, or layered gradient + subtle mineral grain fallback.
 * - Brushed hairline top-start metallic chamfer ([bevelLightColor]) and recessed bottom-end shadow
 *   hairline ([bevelShadowColor]), plus optional [highContrastBorder].
 */
fun Modifier.carvedCeramicSurface(
    shape: Shape,
    surfaceColor: Color,
    elevatedTint: Color,
    bevelLightColor: Color,
    bevelShadowColor: Color,
    light: SpatialLightState = SpatialLightState.StudioDefault,
    eco: Boolean = false,
    highContrastBorder: Color? = null,
): Modifier = this then CarvedCeramicElement(
    shape = shape,
    surfaceColor = surfaceColor,
    elevatedTint = elevatedTint,
    bevelLightColor = bevelLightColor,
    bevelShadowColor = bevelShadowColor,
    light = light,
    eco = eco,
    highContrastBorder = highContrastBorder,
)

internal fun shouldUseSpatialShader(
    light: SpatialLightState,
    eco: Boolean,
    sdkInt: Int = Build.VERSION.SDK_INT,
    softwareEmulatedGpu: Boolean = SpatialLightMath.isSoftwareEmulatedGpu(),
): Boolean = !eco && !softwareEmulatedGpu && light.shadersEnabled && sdkInt >= Build.VERSION_CODES.TIRAMISU

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun createSpatialShader(source: String): RuntimeShader? =
    runCatching { RuntimeShader(source) }.getOrNull()

internal fun directionalGradientPoints(light: SpatialLightState, size: Size): Pair<Offset, Offset> {
    val (startX, startY) = SpatialLightMath.rimHighlightOffset(light, size.width, size.height)
    val start = Offset(startX, startY)
    val end = Offset(size.width - startX, size.height - startY)
    val dx = end.x - start.x
    val dy = end.y - start.y
    return if (dx * dx + dy * dy < 1f) {
        Offset.Zero to Offset(size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
    } else {
        start to end
    }
}

private data class OpticalCrystalElement(
    val shape: Shape,
    val startColor: Color,
    val endColor: Color,
    val specularColor: Color,
    val causticColor: Color,
    val light: SpatialLightState,
    val eco: Boolean,
    val highContrastBorder: Color?,
    val elevationGlowAlpha: Float,
) : ModifierNodeElement<OpticalCrystalNode>() {
    override fun create(): OpticalCrystalNode = OpticalCrystalNode(
        shape = shape,
        startColor = startColor,
        endColor = endColor,
        specularColor = specularColor,
        causticColor = causticColor,
        light = light,
        eco = eco,
        highContrastBorder = highContrastBorder,
        elevationGlowAlpha = elevationGlowAlpha,
    )

    override fun update(node: OpticalCrystalNode) {
        node.shape = shape
        node.startColor = startColor
        node.endColor = endColor
        node.specularColor = specularColor
        node.causticColor = causticColor
        node.light = light
        node.eco = eco
        node.highContrastBorder = highContrastBorder
        node.elevationGlowAlpha = elevationGlowAlpha
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "opticalCrystalSurface"
        properties["shape"] = shape
        properties["eco"] = eco
        properties["elevationGlowAlpha"] = elevationGlowAlpha
    }
}

private class OpticalCrystalNode(
    var shape: Shape,
    var startColor: Color,
    var endColor: Color,
    var specularColor: Color,
    var causticColor: Color,
    var light: SpatialLightState,
    var eco: Boolean,
    var highContrastBorder: Color?,
    var elevationGlowAlpha: Float,
) : Modifier.Node(), DrawModifierNode {

    private val geometryCache = CachedShapeGeometry()
    private var shaderAttempted = false
    private var shaderRunner: CrystalShaderRunner? = null

    override fun ContentDrawScope.draw() {
        if (size.width <= 0f || size.height <= 0f) {
            drawContent()
            return
        }
        val geometry = geometryCache.resolve(shape, size, layoutDirection, this)
        if (!eco && elevationGlowAlpha > 0f) {
            drawUnderSurfaceCaustic(causticColor, light, elevationGlowAlpha)
        }
        val runner = if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) obtainShaderRunner() else null
        val clip = geometry.genericPath
        if (clip != null) {
            clipPath(clip) {
                if (runner != null) {
                    runner.draw(this, null, startColor, endColor, specularColor, causticColor, light)
                } else {
                    drawCrystalFallback(null, startColor, endColor, specularColor, causticColor, light, eco)
                }
                drawCrystalBevelAndRim(geometry.outline, specularColor, causticColor, light, eco, highContrastBorder, clipped = true)
            }
        } else {
            if (runner != null) {
                runner.draw(this, geometry.outline, startColor, endColor, specularColor, causticColor, light)
            } else {
                drawCrystalFallback(geometry.outline, startColor, endColor, specularColor, causticColor, light, eco)
            }
            drawCrystalBevelAndRim(geometry.outline, specularColor, causticColor, light, eco, highContrastBorder, clipped = false)
        }
        drawContent()
    }

    override fun onDetach() {
        shaderRunner = null
        shaderAttempted = false
    }

    private fun obtainShaderRunner(): CrystalShaderRunner? {
        if (!shouldUseSpatialShader(light, eco)) return null
        if (!shaderAttempted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shaderAttempted = true
            shaderRunner = createSpatialShader(SpatialShaderSources.OPTICAL_CRYSTAL_AGSL)
                ?.let(::AgslCrystalShaderRunner)
        }
        return shaderRunner
    }
}

private data class CarvedCeramicElement(
    val shape: Shape,
    val surfaceColor: Color,
    val elevatedTint: Color,
    val bevelLightColor: Color,
    val bevelShadowColor: Color,
    val light: SpatialLightState,
    val eco: Boolean,
    val highContrastBorder: Color?,
) : ModifierNodeElement<CarvedCeramicNode>() {
    override fun create(): CarvedCeramicNode = CarvedCeramicNode(
        shape = shape,
        surfaceColor = surfaceColor,
        elevatedTint = elevatedTint,
        bevelLightColor = bevelLightColor,
        bevelShadowColor = bevelShadowColor,
        light = light,
        eco = eco,
        highContrastBorder = highContrastBorder,
    )

    override fun update(node: CarvedCeramicNode) {
        node.shape = shape
        node.surfaceColor = surfaceColor
        node.elevatedTint = elevatedTint
        node.bevelLightColor = bevelLightColor
        node.bevelShadowColor = bevelShadowColor
        node.light = light
        node.eco = eco
        node.highContrastBorder = highContrastBorder
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "carvedCeramicSurface"
        properties["shape"] = shape
        properties["eco"] = eco
    }
}

private class CarvedCeramicNode(
    var shape: Shape,
    var surfaceColor: Color,
    var elevatedTint: Color,
    var bevelLightColor: Color,
    var bevelShadowColor: Color,
    var light: SpatialLightState,
    var eco: Boolean,
    var highContrastBorder: Color?,
) : Modifier.Node(), DrawModifierNode {

    private val geometryCache = CachedShapeGeometry()
    private var shaderAttempted = false
    private var shaderRunner: CeramicShaderRunner? = null

    override fun ContentDrawScope.draw() {
        if (size.width <= 0f || size.height <= 0f) {
            drawContent()
            return
        }
        val geometry = geometryCache.resolve(shape, size, layoutDirection, this)
        val runner = if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) obtainShaderRunner() else null
        val noise = if (eco) null else NoiseTexture.brush
        val clip = geometry.genericPath
        if (clip != null) {
            clipPath(clip) {
                if (runner != null) {
                    runner.draw(this, null, surfaceColor, elevatedTint, bevelLightColor, bevelShadowColor, light)
                } else {
                    drawCeramicFallback(null, surfaceColor, elevatedTint, bevelLightColor, light, eco, noise)
                }
                drawCeramicChamfers(geometry.outline, bevelLightColor, bevelShadowColor, light, eco, highContrastBorder, clipped = true)
            }
        } else {
            if (runner != null) {
                runner.draw(this, geometry.outline, surfaceColor, elevatedTint, bevelLightColor, bevelShadowColor, light)
            } else {
                drawCeramicFallback(geometry.outline, surfaceColor, elevatedTint, bevelLightColor, light, eco, noise)
            }
            drawCeramicChamfers(geometry.outline, bevelLightColor, bevelShadowColor, light, eco, highContrastBorder, clipped = false)
        }
        drawContent()
    }

    override fun onDetach() {
        shaderRunner = null
        shaderAttempted = false
    }

    private fun obtainShaderRunner(): CeramicShaderRunner? {
        if (!shouldUseSpatialShader(light, eco)) return null
        if (!shaderAttempted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shaderAttempted = true
            shaderRunner = createSpatialShader(SpatialShaderSources.CARVED_CERAMIC_AGSL)
                ?.let(::AgslCeramicShaderRunner)
        }
        return shaderRunner
    }
}

private interface CrystalShaderRunner {
    fun draw(
        scope: DrawScope,
        outline: Outline?,
        startColor: Color,
        endColor: Color,
        specularColor: Color,
        causticColor: Color,
        light: SpatialLightState,
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class AgslCrystalShaderRunner(
    private val shader: RuntimeShader,
) : CrystalShaderRunner {
    private val brush = ShaderBrush(shader)

    override fun draw(
        scope: DrawScope,
        outline: Outline?,
        startColor: Color,
        endColor: Color,
        specularColor: Color,
        causticColor: Color,
        light: SpatialLightState,
    ) {
        shader.setFloatUniform("uResolution", scope.size.width, scope.size.height)
        shader.setFloatUniform(
            "uLight",
            SpatialLightMath.clampTilt(light.tiltX),
            SpatialLightMath.clampTilt(light.tiltY),
        )
        shader.setColorUniform("uColorStart", startColor.toArgb())
        shader.setColorUniform("uColorEnd", endColor.toArgb())
        shader.setColorUniform("uSpecular", specularColor.toArgb())
        shader.setColorUniform("uCaustic", causticColor.toArgb())
        if (outline != null) scope.drawOutline(outline = outline, brush = brush) else scope.drawRect(brush = brush)
    }
}

private interface CeramicShaderRunner {
    fun draw(
        scope: DrawScope,
        outline: Outline?,
        surfaceColor: Color,
        elevatedTint: Color,
        bevelLightColor: Color,
        bevelShadowColor: Color,
        light: SpatialLightState,
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class AgslCeramicShaderRunner(
    private val shader: RuntimeShader,
) : CeramicShaderRunner {
    private val brush = ShaderBrush(shader)

    override fun draw(
        scope: DrawScope,
        outline: Outline?,
        surfaceColor: Color,
        elevatedTint: Color,
        bevelLightColor: Color,
        bevelShadowColor: Color,
        light: SpatialLightState,
    ) {
        shader.setFloatUniform("uResolution", scope.size.width, scope.size.height)
        shader.setFloatUniform(
            "uLight",
            SpatialLightMath.clampTilt(light.tiltX),
            SpatialLightMath.clampTilt(light.tiltY),
        )
        shader.setColorUniform("uSurface", surfaceColor.toArgb())
        shader.setColorUniform("uElevated", elevatedTint.toArgb())
        shader.setColorUniform("uBevelLight", bevelLightColor.toArgb())
        shader.setColorUniform("uBevelShadow", bevelShadowColor.toArgb())
        if (outline != null) scope.drawOutline(outline = outline, brush = brush) else scope.drawRect(brush = brush)
    }
}

private data class ShapeGeometry(val outline: Outline, val genericPath: Path?)

private class CachedShapeGeometry {
    private var lastShape: Shape? = null
    private var lastSize: Size = Size.Unspecified
    private var lastDirection: LayoutDirection? = null
    private var cached: ShapeGeometry? = null

    fun resolve(
        shape: Shape,
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): ShapeGeometry {
        val current = cached
        if (current != null && lastShape == shape && lastSize == size && lastDirection == layoutDirection) {
            return current
        }
        val outline = shape.createOutline(size, layoutDirection, density)
        val genericPath = if (outline is Outline.Generic) {
            Path().apply { addPath(outline.path) }
        } else {
            null
        }
        return ShapeGeometry(outline, genericPath).also {
            lastShape = shape
            lastSize = size
            lastDirection = layoutDirection
            cached = it
        }
    }
}

internal fun insetOutline(outline: Outline, insetPx: Float): Outline {
    if (insetPx <= 0f) return outline
    return when (outline) {
        is Outline.Rectangle -> {
            val r = outline.rect
            val dx = insetPx.coerceAtMost(r.width * 0.5f)
            val dy = insetPx.coerceAtMost(r.height * 0.5f)
            val left = r.left + dx
            val top = r.top + dy
            Outline.Rectangle(Rect(left, top, (r.right - dx).coerceAtLeast(left), (r.bottom - dy).coerceAtLeast(top)))
        }
        is Outline.Rounded -> {
            val rr = outline.roundRect
            val dx = insetPx.coerceAtMost(rr.width * 0.5f)
            val dy = insetPx.coerceAtMost(rr.height * 0.5f)
            val left = rr.left + dx
            val top = rr.top + dy
            Outline.Rounded(
                RoundRect(
                    left = left,
                    top = top,
                    right = (rr.right - dx).coerceAtLeast(left),
                    bottom = (rr.bottom - dy).coerceAtLeast(top),
                    topLeftCornerRadius = shrinkCorner(rr.topLeftCornerRadius, dx, dy),
                    topRightCornerRadius = shrinkCorner(rr.topRightCornerRadius, dx, dy),
                    bottomRightCornerRadius = shrinkCorner(rr.bottomRightCornerRadius, dx, dy),
                    bottomLeftCornerRadius = shrinkCorner(rr.bottomLeftCornerRadius, dx, dy),
                ),
            )
        }
        is Outline.Generic -> outline
    }
}

private fun shrinkCorner(cr: CornerRadius, dx: Float, dy: Float): CornerRadius =
    CornerRadius((cr.x - dx).coerceAtLeast(0f), (cr.y - dy).coerceAtLeast(0f))

private fun DrawScope.fillSurface(outline: Outline?, brush: Brush, alpha: Float = 1f) {
    if (outline != null) {
        drawOutline(outline = outline, brush = brush, alpha = alpha)
    } else {
        drawRect(brush = brush, alpha = alpha)
    }
}

private fun DrawScope.strokeInnerOutline(outline: Outline, brush: Brush, clippedWidthDp: Float, clipped: Boolean) {
    if (clipped) {
        drawOutline(outline = outline, brush = brush, style = Stroke(width = clippedWidthDp.dp.toPx()))
    } else {
        val visiblePx = (clippedWidthDp * 0.5f).dp.toPx()
        drawOutline(outline = insetOutline(outline, visiblePx * 0.5f), brush = brush, style = Stroke(width = visiblePx))
    }
}

private fun DrawScope.strokeInnerOutline(outline: Outline, color: Color, clippedWidthDp: Float, clipped: Boolean) {
    if (clipped) {
        drawOutline(outline = outline, color = color, style = Stroke(width = clippedWidthDp.dp.toPx()))
    } else {
        val visiblePx = (clippedWidthDp * 0.5f).dp.toPx()
        drawOutline(outline = insetOutline(outline, visiblePx * 0.5f), color = color, style = Stroke(width = visiblePx))
    }
}

private fun DrawScope.drawUnderSurfaceCaustic(
    causticColor: Color,
    light: SpatialLightState,
    elevationGlowAlpha: Float,
) {
    val alpha = if (elevationGlowAlpha.isFinite()) elevationGlowAlpha.coerceIn(0f, 1f) else 0f
    if (alpha <= 0f) return
    val (dx, dy) = SpatialLightMath.causticOffset(light, maxShiftPx = CAUSTIC_SHIFT_DP.dp.toPx())
    val spreadX = CAUSTIC_SPREAD_X_DP.dp.toPx()
    val spreadY = CAUSTIC_SPREAD_Y_DP.dp.toPx()
    val center = Offset(size.width * 0.5f + dx, size.height * 0.55f + dy)
    val radius = (max(size.width, size.height) * 0.64f + spreadX).coerceAtLeast(1f)
    val brush = Brush.radialGradient(
        0.0f to causticColor.copy(alpha = alpha * 0.62f),
        0.46f to causticColor.copy(alpha = alpha * 0.24f),
        0.78f to causticColor.copy(alpha = alpha * 0.06f),
        1.0f to Color.Transparent,
        center = center,
        radius = radius,
    )
    drawOval(
        brush = brush,
        topLeft = Offset(-spreadX + dx, -spreadY * 0.4f + dy),
        size = Size(size.width + spreadX * 2f, size.height + spreadY * 1.6f),
    )
}

private fun DrawScope.drawCrystalFallback(
    outline: Outline?,
    startColor: Color,
    endColor: Color,
    specularColor: Color,
    causticColor: Color,
    light: SpatialLightState,
    eco: Boolean,
) {
    val (start, end) = directionalGradientPoints(light, size)
    fillSurface(
        outline = outline,
        brush = Brush.linearGradient(
            colors = listOf(startColor, endColor),
            start = start,
            end = end,
        ),
    )
    if (eco) return
    val specRadius = (max(size.width, size.height) * 0.72f).coerceAtLeast(1f)
    fillSurface(
        outline = outline,
        brush = Brush.radialGradient(
            0.0f to specularColor.copy(alpha = 0.20f),
            0.42f to specularColor.copy(alpha = 0.06f),
            1.0f to Color.Transparent,
            center = start,
            radius = specRadius,
        ),
    )
    val causticRadius = (max(size.width, size.height) * 0.65f).coerceAtLeast(1f)
    fillSurface(
        outline = outline,
        brush = Brush.radialGradient(
            0.0f to causticColor.copy(alpha = 0.16f),
            0.55f to causticColor.copy(alpha = 0.04f),
            1.0f to Color.Transparent,
            center = end,
            radius = causticRadius,
        ),
    )
}

private fun DrawScope.drawCrystalBevelAndRim(
    outline: Outline,
    specularColor: Color,
    causticColor: Color,
    light: SpatialLightState,
    eco: Boolean,
    highContrastBorder: Color?,
    clipped: Boolean,
) {
    val (start, end) = directionalGradientPoints(light, size)
    val bevelBrush = Brush.linearGradient(
        0.0f to specularColor.copy(alpha = if (eco) 0.36f else 0.58f),
        0.48f to specularColor.copy(alpha = if (eco) 0.10f else 0.14f),
        1.0f to Color.Transparent,
        start = start,
        end = end,
    )
    strokeInnerOutline(outline, bevelBrush, CRYSTAL_BEVEL_STROKE_DP, clipped)

    if (!eco) {
        val fresnelBrush = Brush.linearGradient(
            0.0f to Color.Transparent,
            0.52f to causticColor.copy(alpha = 0.08f),
            1.0f to causticColor.copy(alpha = 0.28f),
            start = start,
            end = end,
        )
        strokeInnerOutline(outline, fresnelBrush, FRESNEL_RIM_STROKE_DP, clipped)
    }

    if (highContrastBorder != null) {
        strokeInnerOutline(outline, highContrastBorder, HIGH_CONTRAST_STROKE_DP, clipped)
    }
}

private fun DrawScope.drawCeramicFallback(
    outline: Outline?,
    surfaceColor: Color,
    elevatedTint: Color,
    bevelLightColor: Color,
    light: SpatialLightState,
    eco: Boolean,
    noiseBrush: ShaderBrush?,
) {
    val (start, end) = directionalGradientPoints(light, size)
    fillSurface(
        outline = outline,
        brush = Brush.linearGradient(
            colors = listOf(elevatedTint, surfaceColor),
            start = start,
            end = end,
        ),
    )
    if (eco) return
    val sheenRadius = (max(size.width, size.height) * 0.78f).coerceAtLeast(1f)
    fillSurface(
        outline = outline,
        brush = Brush.radialGradient(
            0.0f to bevelLightColor.copy(alpha = 0.07f),
            0.60f to Color.Transparent,
            center = start,
            radius = sheenRadius,
        ),
    )
    if (noiseBrush != null) {
        fillSurface(outline = outline, brush = noiseBrush, alpha = CERAMIC_NOISE_ALPHA)
    }
}

private fun DrawScope.drawCeramicChamfers(
    outline: Outline,
    bevelLightColor: Color,
    bevelShadowColor: Color,
    light: SpatialLightState,
    eco: Boolean,
    highContrastBorder: Color?,
    clipped: Boolean,
) {
    val (start, end) = directionalGradientPoints(light, size)
    val lightChamferBrush = Brush.linearGradient(
        0.0f to bevelLightColor.copy(alpha = if (eco) 0.34f else 0.58f),
        0.46f to bevelLightColor.copy(alpha = if (eco) 0.08f else 0.14f),
        1.0f to Color.Transparent,
        start = start,
        end = end,
    )
    strokeInnerOutline(outline, lightChamferBrush, CERAMIC_CHAMFER_STROKE_DP, clipped)

    val shadowChamferBrush = Brush.linearGradient(
        0.0f to Color.Transparent,
        0.54f to bevelShadowColor.copy(alpha = if (eco) 0.10f else 0.18f),
        1.0f to bevelShadowColor.copy(alpha = if (eco) 0.40f else 0.68f),
        start = start,
        end = end,
    )
    strokeInnerOutline(outline, shadowChamferBrush, CERAMIC_CHAMFER_STROKE_DP, clipped)

    if (highContrastBorder != null) {
        strokeInnerOutline(outline, highContrastBorder, HIGH_CONTRAST_STROKE_DP, clipped)
    }
}

private const val CAUSTIC_SHIFT_DP = 8f
private const val CAUSTIC_SPREAD_X_DP = 10f
private const val CAUSTIC_SPREAD_Y_DP = 8f
private const val CRYSTAL_BEVEL_STROKE_DP = 2.2f
private const val FRESNEL_RIM_STROKE_DP = 1.6f
private const val CERAMIC_CHAMFER_STROKE_DP = 2.0f
private const val HIGH_CONTRAST_STROKE_DP = 2.0f
private const val CERAMIC_NOISE_ALPHA = 0.022f
