package org.siloserver.silo.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.overlays.CardOverlayVariant
import org.siloserver.silo.common.overlays.LocalCardOverlayUiState
import org.siloserver.silo.common.overlays.cardOverlayLabels
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.overlays.CardWatchStatus
import org.siloserver.silo.overlays.OverlayData

/**
 * Describes a card's contents as one element: [title], what its badges say
 * ([TvCardOverlays] with the same values), then [extras].
 *
 * While any accessibility service runs, Compose rebuilds its accessibility tree
 * every time something on screen moves. On a TV that service is often no screen
 * reader but a launcher, such as Projectivy, and the rebuilding took half of the
 * main thread's time while moving through Home on a Shield. It grows with the
 * number of elements, so a card must not add one for every badge and line.
 * TalkBack says the same as before, since it reads a focused card's contents
 * together.
 *
 * It belongs inside the focusable card, whose own click and focus it would clear.
 */
@Composable
internal fun Modifier.describesCard(
    title: String,
    overlay: OverlayData?,
    userState: MediaItemUserState?,
    wide: Boolean,
    vararg extras: String?,
): Modifier {
    val overlays = LocalCardOverlayUiState.current
    val resources = localizedResources()
    // Runs only when an accessibility service asks.
    return clearAndSetSemantics {
        val badges = cardOverlayLabels(
            data = overlay.takeIf { overlays.enabled },
            prefs = overlays.prefs,
            watchStatus = CardWatchStatus.of(userState),
            variant = if (wide) CardOverlayVariant.Wide else CardOverlayVariant.Poster,
            resources = resources,
        )
        contentDescription = (listOf(title) + badges + extras).filterNot { it.isNullOrBlank() }.joinToString(", ")
    }
}
