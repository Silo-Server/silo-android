package org.siloserver.silo.common.overlays

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.siloserver.silo.model.settings.CardPosterSize
import org.siloserver.silo.overlays.CardWatchStatus
import org.siloserver.silo.overlays.EDGE_INSET
import org.siloserver.silo.overlays.WATCH_STATUS_RESERVE
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverlayScaleTest {

    @Test
    fun textFactorNeverShrinksBadges() {
        assertEquals(1f, OverlayScale.textFactor(0.85f))
        assertEquals(1f, OverlayScale.textFactor(1f))
    }

    @Test
    fun textFactorFollowsLargerTextUpToTheCap() {
        assertEquals(1.15f, OverlayScale.textFactor(1.15f))
        assertEquals(1.3f, OverlayScale.textFactor(1.3f))
        assertEquals(1.35f, OverlayScale.textFactor(1.35f))
        assertEquals(1.35f, OverlayScale.textFactor(2f))
    }

    @Test
    fun textFactorIgnoresAnUnsetFontScale() {
        assertEquals(1f, OverlayScale.textFactor(Float.NaN))
    }

    @Test
    fun posterCardScaleIsWidthAgainstTheWebReference() {
        assertEquals(1f, OverlayScale.cardScale(CardOverlayVariant.Poster, 185f, CardPosterSize.Large))
        assertEquals(0.5f, OverlayScale.cardScale(CardOverlayVariant.Poster, 92.5f, CardPosterSize.Compact))
    }

    @Test
    fun wideCardScaleFollowsThePosterSizeSetting() {
        assertEquals(0.86f, OverlayScale.cardScale(CardOverlayVariant.Wide, 280f, CardPosterSize.Compact))
        assertEquals(1f, OverlayScale.cardScale(CardOverlayVariant.Wide, 280f, CardPosterSize.Standard))
        assertEquals(1.2f, OverlayScale.cardScale(CardOverlayVariant.Wide, 280f, CardPosterSize.Large))
    }

    @Test
    fun heroCardScaleIgnoresThePosterSizeSetting() {
        assertEquals(1f, OverlayScale.cardScale(CardOverlayVariant.Hero, 900f, CardPosterSize.Large))
    }

    @Test
    fun valueIsCardScaleTimesTextFactor() {
        assertEquals(1.2f * 1.35f, OverlayScale.value(cardScale = 1.2f, fontScale = 1.6f))
        assertEquals(0.86f, OverlayScale.value(cardScale = 0.86f, fontScale = 0.9f))
        assertEquals(1.3f, OverlayScale.value(cardScale = 1f, fontScale = 1.3f))
    }

    @Test
    fun artworkSetsIndependentWatchSizesBeforeTextGrowth() {
        val poster = WatchStatusMetrics(140.dp, 210.dp, CardOverlayVariant.Poster, isTv = false, fontScale = 1f)
        assertEquals(16.dp, poster.checkDiameter)
        assertEquals(20.dp, poster.countHeight)
        assertEquals(12.dp, poster.fontSize)

        val dense = WatchStatusMetrics(88.dp, 132.dp, CardOverlayVariant.Poster, isTv = true, fontScale = 2f)
        assertEquals(12.dp * 1.35f, dense.checkDiameter)
        assertEquals(17.dp * 1.35f, dense.countHeight)
        assertEquals(11.5.dp * 1.35f, dense.fontSize)
    }

    @Test
    fun wideCheckUsesStillHeightAndViewingDistance() {
        val wide = CardOverlayVariant.Wide
        assertEquals(18.dp, WatchStatusMetrics(240.dp, 135.dp, wide, isTv = false, fontScale = 1f).checkDiameter)
        assertEquals(24.dp, WatchStatusMetrics(480.dp, 270.dp, wide, isTv = false, fontScale = 1f).checkDiameter)
        assertEquals(12.5.dp, WatchStatusMetrics(180.dp, 100.dp, wide, isTv = true, fontScale = 1f).checkDiameter)
    }

    @Test
    fun wideAndHeroVariantsSuppressRemainingEpisodeCounts() {
        val count = CardWatchStatus.EpisodesLeft(12)
        assertEquals(count, effectiveWatchStatusForVariant(count, CardOverlayVariant.Poster))
        assertEquals(CardWatchStatus.None, effectiveWatchStatusForVariant(count, CardOverlayVariant.Wide))
        assertEquals(CardWatchStatus.None, effectiveWatchStatusForVariant(count, CardOverlayVariant.Hero))
        assertEquals(CardWatchStatus.Watched, effectiveWatchStatusForVariant(CardWatchStatus.Watched, CardOverlayVariant.Wide))
        assertNull(effectiveWatchStatusForVariant(null, CardOverlayVariant.Poster))
    }

    @Test
    fun legacyPosterReserveClearsStandaloneCountCapsuleOnNarrowPosters() {
        val density = Density(density = 1f, fontScale = 1f)
        val narrowUnit = OverlayScale.value(
            OverlayScale.cardScale(CardOverlayVariant.Poster, 100f, CardPosterSize.Standard),
            fontScale = 1f,
        )
        val narrowMetrics = WatchStatusMetrics(100.dp, 150.dp, CardOverlayVariant.Poster, isTv = false, fontScale = 1f)
        val narrowReserve = legacyPosterWatchStatusReservePx(100.dp, 150.dp, isTv = false, fontScale = 1f, unit = narrowUnit, density = density)
        val minStandalone = with(density) { (narrowMetrics.inset + narrowMetrics.countHeight + narrowMetrics.gap).roundToPx() }
        assertEquals(minStandalone, narrowReserve)
        assertTrue(narrowReserve >= 28)

        val largeUnit = OverlayScale.value(
            OverlayScale.cardScale(CardOverlayVariant.Poster, 185f, CardPosterSize.Standard),
            fontScale = 1f,
        )
        val largeReserve = legacyPosterWatchStatusReservePx(185.dp, 277.dp, isTv = false, fontScale = 1f, unit = largeUnit, density = density)
        assertEquals(((EDGE_INSET + WATCH_STATUS_RESERVE) * largeUnit).roundToInt(), largeReserve)
    }
}
