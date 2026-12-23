package org.siloserver.silo.android.ui.components

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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

/**
 * A capsule of iOS's dark Liquid Glass over the content registered on [state].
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
) {
    if (state == null || !supportsLiquidGlass) {
        val colors = MaterialTheme.colorScheme
        Box(
            modifier
                .background(colors.surfaceContainer.copy(alpha = 0.96f), CircleShape)
                .border(0.75.dp, colors.onSurface.copy(alpha = 0.14f), CircleShape)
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
                .glassMaterial(selection, glow)
                .padding(EdgeOutset)
                .hazeGlass(input = HazeInput.Sources(state), style = NeutralGlassStyle),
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

// Haze's blur and edge refraction, calibrated by its author against iOS 27,
// with its own colour grading and lighting off.
private val NeutralGlassStyle = GlassStyle.regular.then {
    // A little softer than Haze's preset, which matched iOS best over posters.
    optics(GlassOptics.regular.copy(depth = OpticalSizeValue.Fixed(0.87f), blurRadius = OpticalSizeValue.Fixed(28.dp)))
    shape(ContinuousRoundedCornerShape(percent = 50))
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
private fun Modifier.glassMaterial(selection: GlassSelection?, glow: () -> Float): Modifier {
    val shader = remember { RuntimeShader(GlassMaterialShader) }
    return graphicsLayer {
        val inset = EdgeOutset.toPx()
        shader.setFloatUniform("capsule", inset, inset, size.width - inset, size.height - inset)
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

/** Signed distance to a capsule and its outward normal, shared by the glass shaders. */
internal const val CapsuleShaderFunctions = """
float capsuleDistance(float2 fromCenter, float2 halfSize) {
    float radius = min(halfSize.x, halfSize.y);
    float2 q = abs(fromCenter) - (halfSize - radius);
    float circular = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
    // Apple's ends ease into the straight sides instead of meeting them at a tangent.
    float ease = (q.x / radius - 0.13) / 0.32;
    return circular + 0.019 * radius * exp(-ease * ease) * step(radius * 0.5, abs(fromCenter.y));
}
float2 capsuleNormal(float2 fromCenter, float2 halfSize) {
    float radius = min(halfSize.x, halfSize.y);
    float2 q = max(abs(fromCenter) - (halfSize - radius), 0.0);
    return sign(fromCenter) * q / max(length(q), 0.001);
}
"""

/**
 * The colours of iOS's dark regular glass, fitted to screenshots of the iOS 27
 * tab bar over flat greys, red and blue. Luminance follows a curve that lifts
 * black and holds white down; colour is slightly more saturated than what is
 * behind. The rim is lit from above and below, and not at the sides.
 */
private const val GlassMaterialShader = """
uniform shader content;
uniform float4 capsule;
uniform float4 selection;
uniform float selectionAmount;
uniform float glow;
uniform float unit;
$CapsuleShaderFunctions
half4 main(float2 p) {
    half4 source = content.eval(p);
    float2 halfSize = (capsule.zw - capsule.xy) * 0.5;
    float2 fromCenter = p - (capsule.xy + capsule.zw) * 0.5;
    float distance = capsuleDistance(fromCenter, halfSize);
    // A dark hairline just outside the sides, none along the top and bottom.
    float upright = abs(capsuleNormal(fromCenter, halfSize).y);
    float outline = clamp(0.7 * unit + 0.5 - distance, 0.0, 1.0) * 0.55 * (1.0 - pow(upright, 1.3));
    half coverage = half(clamp(0.5 - distance, 0.0, 1.0));
    if (coverage <= 0.0 || source.a <= 0.0) return half4(0.0, 0.0, 0.0, half(outline));

    float3 color = source.rgb / source.a;
    float luma = dot(color, float3(0.2126, 0.7152, 0.0722));
    float toned = 0.1216 + luma - 0.412 * luma * luma;
    float3 glass = toned + 1.17 * (color - luma);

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
