package org.siloserver.silo.common.player

import android.util.TypedValue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import org.siloserver.silo.model.settings.SubtitleFontSizePreset

internal sealed interface AndroidSubtitleTextSize {
    data class Fractional(val fraction: Float) : AndroidSubtitleTextSize
    data class FixedSp(val sp: Float) : AndroidSubtitleTextSize
}

internal fun androidSubtitleTextSize(
    presentation: AndroidSubtitlePresentation,
    preset: SubtitleFontSizePreset,
): AndroidSubtitleTextSize = when (presentation) {
    AndroidSubtitlePresentation.Phone -> AndroidSubtitleTextSize.Fractional(
        when (preset) {
            SubtitleFontSizePreset.Small -> 22.5f
            SubtitleFontSizePreset.Medium -> 29.25f
            SubtitleFontSizePreset.Large -> 36f
            SubtitleFontSizePreset.XLarge -> 45f
            SubtitleFontSizePreset.XXLarge -> 54f
        } / 720f,
    )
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

/** Applies a policy result through the corresponding Media3 subtitle-size API. */
@UnstableApi
internal fun applyAndroidSubtitleTextSize(
    subtitleView: SubtitleView,
    textSize: AndroidSubtitleTextSize,
) {
    when (textSize) {
        is AndroidSubtitleTextSize.Fractional -> {
            // Media3 measures fractions inside a child that has already shrunk
            // to fit the padding. Preserve the original size during the lift.
            if (subtitleView.paddingBottom > 0 && subtitleView.height > 0) {
                subtitleView.setFixedTextSize(TypedValue.COMPLEX_UNIT_PX, textSize.fraction * subtitleView.height)
            } else {
                subtitleView.setFractionalTextSize(textSize.fraction)
            }
        }
        is AndroidSubtitleTextSize.FixedSp -> subtitleView.setFixedTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            textSize.sp,
        )
    }
}
