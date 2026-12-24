package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.video.NextUpTransitionGate
import org.siloserver.silo.domain.player.IntroAutoSkipState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvRemoteActionOffersTest {
    @get:Rule val compose = createComposeRule()

    @Test fun localPlayNowWinsBeforeTheNextRemoteOfferRefresh() {
        val actions = TvRemoteActions()
        val gate = NextUpTransitionGate()
        val state = TvPlayerViewModel.UiState(
            contentId = "first",
            sessionId = "session",
            startedContentId = "first",
            isLoading = false,
            showNextUp = true,
            nextUpVideoEnded = true,
            nextEpisode = NextEpisodeState("second", 1, 2, null, null),
        )
        compose.setContent {
            TvRemoteActionOffers(
                actions, state, IntroAutoSkipState.Hidden, IntroAutoSkipState.Hidden, null, solo = true,
                skipIntro = { false }, skipSegment = { false },
                playNext = { gate.begin("second") }, keepWatching = { false },
            )
        }
        compose.runOnIdle {
            val id = actions.visible("first", "session").single().id
            assertTrue(gate.begin("second"))
            assertFalse(actions.consume(id, "first", "session"))
            assertEquals(id, actions.visible("first", "session").single().id)
        }
    }
}
