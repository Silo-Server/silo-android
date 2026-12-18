package org.siloserver.silo.common.overlays

import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.RulerScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BadgeMeasurePolicyTest {

    private data class PlacedChild(
        val x: Int,
        val y: Int,
        val measuredWidth: Int,
        val measuredHeight: Int,
        val scaleX: Float,
        val scaleY: Float,
    )

    private class FakePlaceable(
        width: Int,
        height: Int,
        private val onPlaced: (PlacedChild) -> Unit,
    ) : Placeable() {
        init {
            measuredSize = IntSize(width, height)
        }

        override fun get(alignmentLine: AlignmentLine): Int = AlignmentLine.Unspecified

        override fun placeAt(
            position: IntOffset,
            zIndex: Float,
            layerBlock: (GraphicsLayerScope.() -> Unit)?,
        ) {
            val layer = GraphicsLayerScope()
            layerBlock?.invoke(layer)
            onPlaced(
                PlacedChild(
                    x = position.x,
                    y = position.y,
                    measuredWidth = width,
                    measuredHeight = height,
                    scaleX = layer.scaleX,
                    scaleY = layer.scaleY,
                ),
            )
        }
    }

    private class FakeMeasurable(
        private val naturalWidth: Int,
        private val naturalHeight: Int,
        private val clampToMaxWidth: Boolean = false,
    ) : Measurable {
        override val parentData: Any? = null
        var placed: PlacedChild? = null
            private set

        override fun measure(constraints: Constraints): Placeable {
            val width = if (clampToMaxWidth && constraints.hasBoundedWidth) {
                min(naturalWidth, constraints.maxWidth)
            } else {
                naturalWidth
            }
            return FakePlaceable(width, naturalHeight) { placed = it }
        }

        override fun minIntrinsicWidth(height: Int): Int = naturalWidth
        override fun maxIntrinsicWidth(height: Int): Int = naturalWidth
        override fun minIntrinsicHeight(width: Int): Int = naturalHeight
        override fun maxIntrinsicHeight(width: Int): Int = naturalHeight
    }

    private class FakePlacementScope(
        override val parentWidth: Int,
        override val parentLayoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) : Placeable.PlacementScope()

    private object FakeMeasureScope : MeasureScope {
        override val density: Float = 1f
        override val fontScale: Float = 1f
        override val layoutDirection: LayoutDirection = LayoutDirection.Ltr

        override fun layout(
            width: Int,
            height: Int,
            alignmentLines: Map<AlignmentLine, Int>,
            rulers: (RulerScope.() -> Unit)?,
            placementBlock: Placeable.PlacementScope.() -> Unit,
        ): MeasureResult = object : MeasureResult {
            override val width: Int = width
            override val height: Int = height
            override val alignmentLines: Map<AlignmentLine, Int> = alignmentLines
            override val rulers: (RulerScope.() -> Unit)? = rulers
            override fun placeChildren() {
                FakePlacementScope(width).placementBlock()
            }
        }
    }

    private fun measureAndPlace(
        policy: BadgeMeasurePolicy,
        measurables: List<Measurable>,
        constraints: Constraints,
    ): MeasureResult = with(policy) {
        FakeMeasureScope.measure(measurables, constraints).also { it.placeChildren() }
    }

    @Test
    fun wideUploadedSourceImageStacksAboveScoreWhenFitTopIsFalse() {
        // Simulates a rating badge outside TopStack (fitTop = false, compact = null)
        // whose uploaded source image fills or exceeds the badge's inner width.
        val sourceImage = FakeMeasurable(naturalWidth = 120, naturalHeight = 14, clampToMaxWidth = true)
        val score = FakeMeasurable(naturalWidth = 28, naturalHeight = 12)
        val policy = BadgeMeasurePolicy(
            hasLeading = true,
            preserveAspect = true,
            hasText = true,
            scoreOnly = true,
            paddingVertical = 3,
            normal = BadgeSpacing(left = 4, right = 4, gap = 3),
            compact = null,
        )

        val result = measureAndPlace(policy, listOf(sourceImage, score), Constraints(maxWidth = 100))

        assertEquals(100, result.width)
        // Stacked: 3 (top) + 14 (image) + 3 (gap) + 12 (score) + 3 (bottom) = 35
        assertEquals(35, result.height)
        val placedSource = assertNotNull(sourceImage.placed)
        val placedScore = assertNotNull(score.placed)
        assertEquals(3, placedSource.y)
        assertEquals(3 + 14 + 3, placedScore.y)
        assertTrue(placedScore.scaleX == 1f, "score fits unscaled on its stacked row")
        assertTrue(placedSource.scaleX == placedSource.scaleY, "uploaded source preserves aspect ratio")
    }

    @Test
    fun crowdedSourceAndScoreStackEvenWhenFitTopIsFalseAndSomeRoomRemains() {
        // Source (72) + gap (3) + condensed score (30 * 0.8 = 24) = 99 > inner (92).
        val sourceImage = FakeMeasurable(naturalWidth = 72, naturalHeight = 14, clampToMaxWidth = true)
        val score = FakeMeasurable(naturalWidth = 30, naturalHeight = 12)
        val policy = BadgeMeasurePolicy(
            hasLeading = true,
            preserveAspect = true,
            hasText = true,
            scoreOnly = true,
            paddingVertical = 3,
            normal = BadgeSpacing(left = 4, right = 4, gap = 3),
            compact = null,
        )

        val result = measureAndPlace(policy, listOf(sourceImage, score), Constraints(maxWidth = 100))

        assertEquals(80, result.width) // 4 + max(72, 30) + 4
        assertEquals(35, result.height)
        val placedSource = assertNotNull(sourceImage.placed)
        val placedScore = assertNotNull(score.placed)
        assertEquals(3, placedSource.y)
        assertEquals(20, placedScore.y)
    }

    @Test
    fun sourceAndScoreStaySingleLineWhenTheyFitWithoutFitTop() {
        val sourceImage = FakeMeasurable(naturalWidth = 32, naturalHeight = 14, clampToMaxWidth = true)
        val score = FakeMeasurable(naturalWidth = 28, naturalHeight = 12)
        val policy = BadgeMeasurePolicy(
            hasLeading = true,
            preserveAspect = true,
            hasText = true,
            scoreOnly = true,
            paddingVertical = 3,
            normal = BadgeSpacing(left = 4, right = 4, gap = 3),
            compact = null,
        )

        val result = measureAndPlace(policy, listOf(sourceImage, score), Constraints(maxWidth = 100))

        assertEquals(4 + 32 + 3 + 28 + 4, result.width)
        assertEquals(3 + 14 + 3, result.height)
        val placedSource = assertNotNull(sourceImage.placed)
        val placedScore = assertNotNull(score.placed)
        assertEquals(4, placedSource.x)
        assertEquals(4 + 32 + 3, placedScore.x)
        assertEquals(3, placedSource.y)
        assertEquals(4, placedScore.y)
    }

    @Test
    fun zeroInnerWidthSkipsShellAndChildren() {
        val sourceImage = FakeMeasurable(naturalWidth = 24, naturalHeight = 14, clampToMaxWidth = true)
        val score = FakeMeasurable(naturalWidth = 24, naturalHeight = 12)
        val policy = BadgeMeasurePolicy(
            hasLeading = true,
            preserveAspect = true,
            hasText = true,
            scoreOnly = true,
            paddingVertical = 3,
            normal = BadgeSpacing(left = 6, right = 6, gap = 3),
            compact = null,
        )

        val result = measureAndPlace(policy, listOf(sourceImage, score), Constraints(maxWidth = 10))

        assertEquals(0, result.width)
        assertEquals(0, result.height)
        assertNull(sourceImage.placed)
        assertNull(score.placed)
    }

    @Test
    fun iconlessBadgeWithZeroMeasuredTextSkipsEmptyShell() {
        // When 0 < inner < ellipsisWidth on an iconless badge, BasicText measures 0px wide;
        // the badge must collapse to 0x0 rather than painting an empty padded shell.
        val label = FakeMeasurable(naturalWidth = 0, naturalHeight = 12)
        val policy = BadgeMeasurePolicy(
            hasLeading = false,
            preserveAspect = false,
            hasText = true,
            scoreOnly = false,
            paddingVertical = 3,
            normal = BadgeSpacing(left = 4, right = 4, gap = 0),
            compact = null,
        )

        val result = measureAndPlace(policy, listOf(label), Constraints(maxWidth = 12))

        assertEquals(0, result.width)
        assertEquals(0, result.height)
        assertNull(label.placed)
    }

    @Test
    fun nonPlateRatingStacksSourceAboveScoreWhenCrowdedWithoutFitTop() {
        // Non-plate rating (e.g. "IMDb 8.5") on an unwatched card, rail, or bottom corner
        // (fitTop = false, compact = null) stacks when condensed single-line width exceeds inner.
        val singleLine = FakeMeasurable(naturalWidth = 60, naturalHeight = 12)
        val source = FakeMeasurable(naturalWidth = 30, naturalHeight = 12)
        val score = FakeMeasurable(naturalWidth = 20, naturalHeight = 12)
        val policy = BadgeMeasurePolicy(
            hasLeading = false,
            preserveAspect = false,
            hasText = true,
            scoreOnly = false,
            hasStackedScoreFallback = true,
            paddingVertical = 3,
            normal = BadgeSpacing(left = 4, right = 4, gap = 0, stackGap = 3),
            compact = null,
        )

        // maxWidth = 48 -> inner = 40; condensed single-line = 60 * 0.8 = 48 > 40 -> stack.
        val result = measureAndPlace(policy, listOf(singleLine, source, score), Constraints(maxWidth = 48))

        assertEquals(4 + 30 + 4, result.width)
        assertEquals(3 + 12 + 3 + 12 + 3, result.height)
        assertNull(singleLine.placed)
        val placedSource = assertNotNull(source.placed)
        val placedScore = assertNotNull(score.placed)
        assertEquals(4, placedSource.x)
        assertEquals(3, placedSource.y)
        assertEquals(4 + (30 - 20) / 2, placedScore.x)
        assertEquals(3 + 12 + 3, placedScore.y)
    }

    @Test
    fun nonPlateRatingStaysSingleLineWhenItFitsWithoutFitTop() {
        val singleLine = FakeMeasurable(naturalWidth = 50, naturalHeight = 12)
        val source = FakeMeasurable(naturalWidth = 28, naturalHeight = 12)
        val score = FakeMeasurable(naturalWidth = 18, naturalHeight = 12)
        val policy = BadgeMeasurePolicy(
            hasLeading = false,
            preserveAspect = false,
            hasText = true,
            scoreOnly = false,
            hasStackedScoreFallback = true,
            paddingVertical = 3,
            normal = BadgeSpacing(left = 4, right = 4, gap = 0, stackGap = 3),
            compact = null,
        )

        val result = measureAndPlace(policy, listOf(singleLine, source, score), Constraints(maxWidth = 80))

        assertEquals(4 + 50 + 4, result.width)
        assertEquals(3 + 12 + 3, result.height)
        val placedLine = assertNotNull(singleLine.placed)
        assertEquals(4, placedLine.x)
        assertEquals(3, placedLine.y)
        assertEquals(1f, placedLine.scaleX)
        assertNull(source.placed)
        assertNull(score.placed)
    }
}
