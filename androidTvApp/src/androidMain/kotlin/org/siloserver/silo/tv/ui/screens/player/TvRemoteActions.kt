package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import java.util.UUID
import org.siloserver.silo.cast.SiloCastContextAction
import org.siloserver.silo.common.player.video.ManualMarkerKind
import org.siloserver.silo.domain.player.IntroAutoSkipState

/** Main thread only. Keep a prompt's identity across countdown ticks and retire it on dismissal. */
internal class TvRemoteActions {
    private data class Offer(
        val action: SiloCastContextAction,
        val invoke: () -> Boolean,
        var consumed: Boolean = false,
    )
    private var contentId: String? = null
    private var sessionId: String? = null
    private val offers = mutableMapOf<String, Offer>()

    fun select(content: String, session: String?) {
        if (contentId != content || sessionId != session) {
            offers.clear()
            contentId = content
            sessionId = session
        }
    }

    fun update(name: String, visible: Boolean, remaining: Int?, perform: () -> Boolean) {
        if (!visible) {
            offers.remove(name)
            return
        }
        val previous = offers[name]
        val id = previous?.action?.id ?: UUID.randomUUID().toString()
        offers[name] = Offer(SiloCastContextAction(id, name, remaining), perform, previous?.consumed == true)
    }

    fun visible(content: String, session: String?): List<SiloCastContextAction> {
        if (content != contentId || session != sessionId) return emptyList()
        return offers.values.mapNotNull { if (it.consumed) null else it.action }
    }

    fun consume(id: String, content: String, session: String?): Boolean {
        if (content != contentId || session != sessionId) return false
        val offer = offers.values.firstOrNull { it.action.id == id && !it.consumed } ?: return false
        if (!offer.invoke()) return false
        offer.consumed = true
        return true
    }
}

@Composable
internal fun TvRemoteActionOffers(
    actions: TvRemoteActions,
    state: TvPlayerViewModel.UiState,
    intro: IntroAutoSkipState,
    segment: IntroAutoSkipState,
    kind: ManualMarkerKind?,
    solo: Boolean,
    skipIntro: () -> Boolean,
    skipSegment: () -> Boolean,
    playNext: () -> Boolean,
    keepWatching: () -> Boolean,
) {
    SideEffect {
        actions.select(state.contentId, state.sessionId)
        val ready = !state.isLoading && !state.isNextUpTransitioning && !state.awaitingFirstFrame && state.error == null && !state.hudOpen
        val showNext = ready && solo && state.showNextUp
        val canSkip = ready && !state.showNextUp
        val skipSegmentVisible = canSkip && segment.isVisible && segment !is IntroAutoSkipState.Skipped
        actions.update(SiloCastContextAction.SkipIntro, canSkip && intro.isVisible && intro !is IntroAutoSkipState.Skipped,
            intro.secondsRemainingOrNull, skipIntro)
        actions.update(SiloCastContextAction.SkipRecap, skipSegmentVisible && kind == ManualMarkerKind.Recap,
            segment.secondsRemainingOrNull, skipSegment)
        actions.update(SiloCastContextAction.SkipCredits, skipSegmentVisible && kind == ManualMarkerKind.Credits,
            segment.secondsRemainingOrNull, skipSegment)
        actions.update(SiloCastContextAction.PlayNext, showNext && state.nextEpisode != null && state.shuffle == null,
            state.nextUpCountdownSeconds, playNext)
        actions.update(SiloCastContextAction.KeepWatching, showNext && !state.nextUpVideoEnded &&
            (state.nextUpStartFailure == null || state.nextUpEarlyEnd != null), null, keepWatching)
    }
}
