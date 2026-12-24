package org.siloserver.silo.android.ui.navigation

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.components.CapsuleShaderFunctions

/**
 * The tab bar's motion, shared by every page. Each tab composes its own bar, so
 * the pill's position has to live above them to glide from one tab to the next.
 */
internal val LocalTabBarMotion = staticCompositionLocalOf<TabBarMotion?> { null }

@Composable
internal fun rememberTabBarMotion(): TabBarMotion {
    val scope = rememberCoroutineScope()
    return remember(scope) { TabBarMotion(scope) }
}

/**
 * Where the selection pill is, and how far it has lifted into a lens.
 *
 * Positions are in tabs from the start of the bar, so 1.5 is halfway between
 * the second and third. The springs are timed to a recording of the iOS 27 bar.
 */
@Stable
internal class TabBarMotion(private val scope: CoroutineScope) {
    private val positionAnimation = Animatable(0f, visibilityThreshold = 0.001f)
    private val liftAnimation = Animatable(0f, visibilityThreshold = 0.001f)
    private var tabCount = 0
    private var travel: Job? = null

    /** A finger is holding the pill. */
    var isHeld by mutableStateOf(false)
        private set

    val position: Float get() = positionAnimation.value

    /** Tabs per second, for stretching the lens as it moves. */
    val velocity: Float get() = positionAnimation.velocity

    /** 0 is the resting pill, 1 the lens. */
    val lift: Float get() = liftAnimation.value.coerceIn(0f, 1f)

    /** The selected tab is [index] of [tabs]: glide there, or jump when the tabs themselves changed. */
    fun settleOn(index: Int, tabs: Int) {
        if (isHeld) return
        val target = index.toFloat()
        if (tabs != tabCount) {
            tabCount = tabs
            travel?.cancel()
            travel = scope.launch {
                positionAnimation.snapTo(target)
                liftAnimation.snapTo(0f)
            }
        } else if (positionAnimation.targetValue != target) {
            glideTo(target)
        }
    }

    fun hold(at: Float) {
        isHeld = true
        travel?.cancel()
        // Separate from the position, which every finger movement retargets.
        travel = scope.launch { liftAnimation.animateTo(1f, spring(dampingRatio = 0.75f, stiffness = 700f)) }
        scope.launch { positionAnimation.animateTo(at, spring(dampingRatio = 1f, stiffness = 900f)) }
    }

    fun dragTo(position: Float) {
        scope.launch { positionAnimation.animateTo(position, spring(dampingRatio = 1f, stiffness = 1800f)) }
    }

    fun release(index: Int) {
        isHeld = false
        glideTo(index.toFloat())
    }

    private fun glideTo(target: Float) {
        travel?.cancel()
        travel = scope.launch {
            coroutineScope {
                val rise = launch { liftAnimation.animateTo(1f, spring(dampingRatio = 1f, stiffness = 900f)) }
                launch { positionAnimation.animateTo(target, spring(dampingRatio = 0.85f, stiffness = 420f)) }
                // The lens settles back into the pill as it arrives.
                snapshotFlow { abs(positionAnimation.value - target) }.first { it < 0.06f }
                rise.cancel()
                liftAnimation.animateTo(0f, spring(dampingRatio = 0.9f, stiffness = 380f))
            }
        }
    }
}

/**
 * Draws this layer through the lifted pill: the middle is magnified, and the
 * edge bends and splits the light like the iOS 27 tab bar's lens. [lens] is in
 * this layer's pixels, and the layer must be opaque inside it. With [lift] at 0
 * nothing is added to the drawing.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun Modifier.tabBarLens(lens: () -> Rect, lift: () -> Float): Modifier {
    val shader = remember { RuntimeShader(TabBarLensShader) }
    return graphicsLayer {
        val amount = lift()
        if (amount <= 0.01f) return@graphicsLayer
        val bounds = lens()
        shader.setFloatUniform("center", bounds.center.x, bounds.center.y)
        shader.setFloatUniform("halfSize", bounds.width / 2f, bounds.height / 2f)
        shader.setFloatUniform("lift", amount)
        shader.setFloatUniform("unit", density)
        renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    }
}

private const val TabBarLensShader = """
uniform shader content;
uniform float2 center;
uniform float2 halfSize;
uniform float lift;
uniform float unit;
$CapsuleShaderFunctions
half4 main(float2 p) {
    float2 fromCenter = p - center;
    float distance = capsuleDistance(fromCenter, halfSize);
    if (distance > unit) return content.eval(p);

    float depth = max(-distance, 0.0) / unit;
    float2 normal = capsuleNormal(fromCenter, halfSize);
    // Magnified in the middle. The rounded ends fold what they cover inward;
    // the top and bottom show what lies just outside. Both split the light.
    float edge = clamp(1.0 - depth / 14.0, 0.0, 1.0);
    float curve = (1.0 - sqrt(1.0 - edge * edge)) * unit * lift;
    float upright = normal.y * normal.y;
    float zoom = mix(1.0, mix(1.17, 1.0, upright * edge), lift);
    float2 bend = float2(-normal.x * 22.0, normal.y * 8.0) * curve;
    float2 fringe = float2(mix(-0.22 * bend.x, 5.0 * curve, upright), 0.0);
    float2 seen = center + fromCenter / zoom + bend;
    half4 middle = content.eval(seen);
    half3 color = half3(content.eval(seen + fringe).r, middle.g, content.eval(seen - fringe).b);

    // A thin dark outline, with light catching the top and bottom edges.
    float line = clamp(1.0 - abs(distance / unit + 0.2) / 0.5, 0.0, 1.0);
    color = mix(color, half3(0.0), half(0.35 * line * lift));
    float shine = max(0.0, 1.0 - abs(depth - 1.0) / 0.9) * pow(abs(normal.y), 3.0);
    color += half(0.22 * shine * lift);

    half4 inside = half4(clamp(color, 0.0, 1.0), 1.0) * middle.a;
    return mix(content.eval(p), inside, half(clamp(0.5 - distance, 0.0, 1.0)));
}
"""
