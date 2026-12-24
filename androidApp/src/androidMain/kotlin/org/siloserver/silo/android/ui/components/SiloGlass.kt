package org.siloserver.silo.android.ui.components

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.view.View
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.glass.ContinuousRoundedCornerShape
import dev.chrisbanes.haze.glass.GlassOptics
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.OpticalSizeValue
import dev.chrisbanes.haze.glass.hazeGlass

/** Whether this Android can bend and tone what is behind the glass (runtime shaders). */
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.TIRAMISU)
internal val supportsLiquidGlass: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

/** The darker capsule iOS draws inside the glass behind the selected item. */
internal class GlassSelection(
    /** Its bounds in pixels from the glass's top left. Read while drawing. */
    val bounds: () -> Rect,
    /** 0 hides it, 1 draws it fully. Read while drawing. */
    val amount: () -> Float,
)

/** The app's content for menu glass to show, and the [window] it is drawn in. */
internal class GlassBackdrop(val content: HazeState, val window: View)

/**
 * What a menu's glass shows through, registered by the navigation root. Null
 * where the app can't be sampled, such as over video, and menus then use the
 * dense dark surface. So does a menu opened from a sheet or a dialog, which has
 * a window of its own that [GlassBackdrop.content] doesn't include.
 */
internal val LocalGlassBackdrop = staticCompositionLocalOf<GlassBackdrop?> { null }

/**
 * A capsule of iOS's dark Liquid Glass over the content registered on [state],
 * or a rounded panel of it when [cornerRadius] is set. A panel holds text, so
 * its glass is denser, as in iOS menus: fully diffused, and never brighter than
 * a mid grey.
 *
 * Haze blurs and bends the backdrop with neutral colours. [GlassMaterialShader]
 * then applies the material's colours, which were measured from the iOS 27 tab
 * bar. Below Android 13, or without a [state], this is the dense dark surface
 * the tab bar had before, so labels stay legible.
 */
@Composable
internal fun SiloGlassCapsule(
    state: HazeState?,
    modifier: Modifier = Modifier,
    selection: GlassSelection? = null,
    /** Extra light while the glass is pressed, 0 to 1. Read while drawing. */
    glow: () -> Float = { 0f },
    cornerRadius: Dp? = null,
) {
    if (state == null || !supportsLiquidGlass) {
        val colors = MaterialTheme.colorScheme
        val shape = cornerRadius?.let { RoundedCornerShape(it) } ?: CircleShape
        Box(
            modifier
                .background(colors.surfaceContainer.copy(alpha = 0.96f), shape)
                .border(0.75.dp, colors.onSurface.copy(alpha = 0.14f), shape)
                .drawBehind {
                    val amount = selection?.amount?.invoke() ?: 0f
                    if (amount <= 0f) return@drawBehind
                    val pill = selection!!.bounds()
                    drawRoundRect(
                        color = colors.onSurface,
                        topLeft = pill.topLeft,
                        size = pill.size,
                        cornerRadius = CornerRadius(pill.height / 2f),
                        alpha = 0.14f * amount,
                    )
                },
        )
        return
    }
    Box(modifier) {
        Box(
            Modifier
                .fillMaxSize()
                .outset(EdgeOutset)
                .glassMaterial(cornerRadius, selection, glow)
                .padding(EdgeOutset)
                .hazeGlass(input = HazeInput.Sources(state), style = rememberNeutralGlassStyle(cornerRadius)),
        )
    }
}

/** Lays the content out [by] larger on every side without changing the reported size. */
internal fun Modifier.outset(by: Dp): Modifier = layout { measurable, constraints ->
    val px = by.roundToPx()
    val placeable = measurable.measure(constraints.offset(px * 2, px * 2))
    layout(placeable.width - px * 2, placeable.height - px * 2) { placeable.place(-px, -px) }
}

// Room for the hairline outline, which sits just outside the capsule.
private val EdgeOutset = 2.dp

// Haze compares styles by identity, so each radius keeps one.
@Composable
private fun rememberNeutralGlassStyle(cornerRadius: Dp?): GlassStyle =
    if (cornerRadius == null) CapsuleGlassStyle else remember(cornerRadius) { neutralGlassStyle(ContinuousRoundedCornerShape(cornerRadius), depth = 1f) }

// A capsule lets a little of the sharp backdrop through, which matched iOS best over posters.
private val CapsuleGlassStyle = neutralGlassStyle(ContinuousRoundedCornerShape(percent = 50), depth = 0.87f)

// Haze's blur and edge refraction, calibrated by its author against iOS 27,
// with its own colour grading and lighting off.
private fun neutralGlassStyle(glassShape: ContinuousRoundedCornerShape, depth: Float) = GlassStyle.regular.then {
    optics(GlassOptics.regular.copy(depth = OpticalSizeValue.Fixed(depth), blurRadius = OpticalSizeValue.Fixed(28.dp)))
    shape(glassShape)
    whitePoint(0f)
    contrast(0f)
    chromaMultiplier(1f)
    ambientResponse(0f)
    specularIntensity(0f)
    edgeShadow(Color.Transparent)
    rimHighlight(0f, 1.dp, 0f)
    edgeOutline(Color.Transparent, 0.dp)
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun Modifier.glassMaterial(cornerRadius: Dp?, selection: GlassSelection?, glow: () -> Float): Modifier {
    val shader = remember { RuntimeShader(GlassMaterialShader) }
    return graphicsLayer {
        val inset = EdgeOutset.toPx()
        shader.setFloatUniform("capsule", inset, inset, size.width - inset, size.height - inset)
        val capsuleRadius = (size.minDimension - inset * 2) / 2f
        shader.setFloatUniform("cornerRadius", cornerRadius?.toPx()?.coerceAtMost(capsuleRadius) ?: capsuleRadius)
        if (cornerRadius == null) {
            shader.setFloatUniform("tone", 0.1216f, 1f, -0.412f)
            shader.setFloatUniform("saturation", 1.17f)
        } else {
            shader.setFloatUniform("tone", 0.14f, 0.80f, -0.44f)
            shader.setFloatUniform("saturation", 0.9f)
        }
        shader.setFloatUniform("unit", density)
        shader.setFloatUniform("glow", glow())
        val amount = selection?.amount?.invoke() ?: 0f
        val bounds = if (amount > 0f) selection!!.bounds() else Rect.Zero
        shader.setFloatUniform(
            "selection",
            bounds.left + inset,
            bounds.top + inset,
            bounds.right + inset,
            bounds.bottom + inset,
        )
        shader.setFloatUniform("selectionAmount", amount)
        renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    }
}

/** Signed distance to a rounded rectangle and its outward normal, shared by the glass shaders. */
internal const val CapsuleShaderFunctions = """
float roundedDistance(float2 fromCenter, float2 halfSize, float radius) {
    float2 q = abs(fromCenter) - (halfSize - radius);
    float circular = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
    // Apple's ends ease into the straight sides instead of meeting them at a tangent.
    float ease = (q.x / radius - 0.13) / 0.32;
    return circular + 0.019 * radius * exp(-ease * ease) * step(radius * 0.5, abs(fromCenter.y));
}
float2 roundedNormal(float2 fromCenter, float2 halfSize, float radius) {
    float2 q = max(abs(fromCenter) - (halfSize - radius), 0.0);
    return sign(fromCenter) * q / max(length(q), 0.001);
}
float capsuleDistance(float2 fromCenter, float2 halfSize) {
    return roundedDistance(fromCenter, halfSize, min(halfSize.x, halfSize.y));
}
float2 capsuleNormal(float2 fromCenter, float2 halfSize) {
    return roundedNormal(fromCenter, halfSize, min(halfSize.x, halfSize.y));
}
"""

/**
 * The colours of iOS's dark regular glass, fitted to screenshots of the iOS 27
 * tab bar over flat greys, red and blue, and of its menus over artwork.
 * Luminance follows the curve in `tone`, which lifts black and holds white
 * down. The rim is lit from above and below, and not at the sides.
 */
private const val GlassMaterialShader = """
uniform shader content;
uniform float4 capsule;
uniform float4 selection;
uniform float selectionAmount;
uniform float cornerRadius;
uniform float3 tone;
uniform float saturation;
uniform float glow;
uniform float unit;
$CapsuleShaderFunctions
half4 main(float2 p) {
    half4 source = content.eval(p);
    float2 halfSize = (capsule.zw - capsule.xy) * 0.5;
    float2 fromCenter = p - (capsule.xy + capsule.zw) * 0.5;
    float distance = roundedDistance(fromCenter, halfSize, cornerRadius);
    // A dark hairline just outside the sides, none along the top and bottom.
    float upright = abs(roundedNormal(fromCenter, halfSize, cornerRadius).y);
    float outline = clamp(0.7 * unit + 0.5 - distance, 0.0, 1.0) * 0.55 * (1.0 - pow(upright, 1.3));
    half coverage = half(clamp(0.5 - distance, 0.0, 1.0));
    if (coverage <= 0.0 || source.a <= 0.0) return half4(0.0, 0.0, 0.0, half(outline));

    float3 color = source.rgb / source.a;
    float luma = dot(color, float3(0.2126, 0.7152, 0.0722));
    float toned = tone.x + tone.y * luma + tone.z * luma * luma;
    float3 glass = toned + saturation * (color - luma);

    if (selectionAmount > 0.0) {
        float2 selectionHalf = (selection.zw - selection.xy) * 0.5;
        float inside = capsuleDistance(p - (selection.xy + selection.zw) * 0.5, selectionHalf);
        float3 selected = 0.873 * toned - 0.0706 + 1.2 * (glass - toned);
        glass = mix(glass, selected, selectionAmount * clamp(0.5 - inside, 0.0, 1.0));
    }

    float depth = max(-distance, 0.0) / unit;
    float facing = pow(upright, 2.5);
    float rim = 0.2 * max(0.0, 1.0 - depth / 1.23) + 0.063 * exp(-depth / 2.6);
    glass += rim * facing * (1.0 - 0.6 * toned) + 0.06 * glow;

    return half4(half3(clamp(glass, 0.0, 1.0)) * coverage, max(coverage, half(outline)));
}
"""
