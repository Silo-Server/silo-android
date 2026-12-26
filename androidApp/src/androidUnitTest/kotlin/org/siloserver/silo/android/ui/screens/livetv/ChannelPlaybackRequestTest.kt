package org.siloserver.silo.android.ui.screens.livetv

import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.viewmodel.GuideUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChannelPlaybackRequestTest {
    @Test
    fun guideStopsBookOnlyAfterApprovalAndBeforeSelectingEitherChannelType() {
        for (mode in listOf("virtual", "live")) {
            val viewer = LiveViewer()
            val station = TvChannel("1", "One", mode = mode)
            var pending: (() -> Unit)? = null
            var stops = 0
            val request = channelPlaybackRequest(
                guard = { pending = it },
                stopAudiobook = {
                    assertNull(viewer.channel)
                    stops++
                },
                afterSoloVideo = { it() },
            )

            viewer.watch(station, GuideUiState(), request)
            assertEquals(0, stops)
            pending = null // Dismiss the party dialog.
            assertNull(viewer.channel)
            viewer.watch(station, GuideUiState(), request)
            assertEquals(0, stops)
            requireNotNull(pending).invoke()
            assertEquals(1, stops)
            assertEquals(station, viewer.channel)
        }
    }

    @Test
    fun immediateRetryStopsBookAndSoloVideoBeforeRestartingPlayer() {
        val events = mutableListOf<String>()
        val request = channelPlaybackRequest(
            guard = { it() },
            stopAudiobook = { events += "book" },
            afterSoloVideo = { start -> events += "video"; start() },
        )
        request { events += "retry" }
        assertEquals(listOf("book", "video", "retry"), events)
    }
}
