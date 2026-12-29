package org.siloserver.silo.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.overlays.CardOverlayVariant
import org.siloserver.silo.common.overlays.LocalCardOverlayUiState
import org.siloserver.silo.common.overlays.cardOverlayLabels
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.overlays.CardWatchStatus
import org.siloserver.silo.overlays.OverlayData
import kotlin.math.roundToInt

/**
 * Describes a card's contents as one element: [title], what its badges say
 * ([TvCardOverlays] with the same values), then [extras], with how far
 * [progress] says it was watched.
 *
 * While any accessibility service runs, Compose rebuilds its accessibility tree
 * every time something on screen moves. On a TV that service is often no screen
 * reader but a launcher, such as Projectivy, and the rebuilding took half of the
 * main thread's time while moving through Home on a Shield. It grows with the
 * number of elements, so a card must not add one for every badge and line.
 * TalkBack loses nothing, since it reads a focused card's contents together.
 *
 * Goes to [TvFocusCard], which adds it to the card's own click and focus.
 */
@Composable
internal fun cardDescription(
    title: String,
    overlay: OverlayData?,
    userState: MediaItemUserState?,
    wide: Boolean,
    progress: Float?,
    vararg extras: String?,
): SemanticsPropertyReceiver.() -> Unit {
    val overlays = LocalCardOverlayUiState.current
    val resources = localizedResources()
    // Runs only when an accessibility service asks.
    return {
        val badges = cardOverlayLabels(
            // The caption in [title] often has the year, which can be a badge too.
            data = overlay?.takeIf { overlays.enabled }?.let { data ->
                val year = data.year
                if (year != null && LocaleFormat.integer(year) in title) data.copy(year = null) else data
            },
            prefs = overlays.prefs,
            watchStatus = CardWatchStatus.of(userState),
            variant = if (wide) CardOverlayVariant.Wide else CardOverlayVariant.Poster,
            resources = resources,
        )
        contentDescription = (listOf(title) + badges + extras).filterNot { it.isNullOrBlank() }.joinToString(", ")
        // As WatchProgressBar says it, which draws nothing at 0. As a range it
        // would have the whole card announced as a progress bar.
        if (progress != null && progress > 0f) {
            stateDescription = LocaleFormat.percent((progress * 100).roundToInt().coerceIn(1, 100))
        }
    }
}
