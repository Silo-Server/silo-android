package org.siloserver.silo.common.player

import android.util.DisplayMetrics
import android.util.TypedValue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import org.siloserver.silo.model.settings.SubtitleFontSizePreset

internal sealed interface AndroidSubtitleTextSize {
    data class FixedPx(val px: Float) : AndroidSubtitleTextSize
    data class FixedSp(val sp: Float) : AndroidSubtitleTextSize
}

/**
 * Phone sizes are lines of a 720-line picture, scaled to the largest 16:9
 * picture that fits [playerWidthPx] and [windowHeightPx]. The video's own shape
 * is not an input, so a setting draws the same text for an episode and a wide
 * film, and before the video has loaded. The height is the window's because the
 * player view itself takes a wide film's shape when it fills the screen.
 */
internal fun androidSubtitleTextSize(
    presentation: AndroidSubtitlePresentation,
    preset: SubtitleFontSizePreset,
    playerWidthPx: Int,
    windowHeightPx: Int,
): AndroidSubtitleTextSize = when (presentation) {
    AndroidSubtitlePresentation.Phone -> {
        val lines = when (preset) {
            SubtitleFontSizePreset.Small -> 22.5f
            SubtitleFontSizePreset.Medium -> 29.25f
            SubtitleFontSizePreset.Large -> 36f
            SubtitleFontSizePreset.XLarge -> 45f
            SubtitleFontSizePreset.XXLarge -> 54f
        }
        AndroidSubtitleTextSize.FixedPx(lines / 720f * minOf(playerWidthPx * 9f / 16f, windowHeightPx.toFloat()))
    }
    AndroidSubtitlePresentation.Television -> AndroidSubtitleTextSize.FixedSp(
        when (preset) {
            SubtitleFontSizePreset.Small -> 18f
            SubtitleFontSizePreset.Medium -> 22f
            SubtitleFontSizePreset.Large -> 26f
            SubtitleFontSizePreset.XLarge -> 32f
            SubtitleFontSizePreset.XXLarge -> 40f
        },
    )
}

/** Sets the subtitle text size for [playerView] as it is laid out now. */
@UnstableApi
internal fun applySubtitleTextSize(
    playerView: PlayerView,
    presentation: AndroidSubtitlePresentation,
    preset: SubtitleFontSizePreset,
) {
    val subtitleView = playerView.subtitleView ?: return
    when (val size = androidSubtitleTextSize(presentation, preset, playerView.width, playerView.rootView.height)) {
        is AndroidSubtitleTextSize.FixedPx -> subtitleView.setFixedTextSize(TypedValue.COMPLEX_UNIT_PX, size.px)
        is AndroidSubtitleTextSize.FixedSp -> subtitleView.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, size.sp)
    }
}

/** The size [applySubtitleTextSize] gives the text of [playerView], in pixels. */
@UnstableApi
internal fun subtitleTextSizePx(
    playerView: PlayerView,
    presentation: AndroidSubtitlePresentation,
    preset: SubtitleFontSizePreset,
): Float = androidSubtitleTextSize(presentation, preset, playerView.width, playerView.rootView.height)
    .px(playerView.resources.displayMetrics)

internal fun AndroidSubtitleTextSize.px(metrics: DisplayMetrics): Float = when (this) {
    is AndroidSubtitleTextSize.FixedPx -> px
    is AndroidSubtitleTextSize.FixedSp -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
}
