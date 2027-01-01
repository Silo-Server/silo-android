package org.siloserver.silo.tv.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.tv.ui.navigation.TvRoute
import org.siloserver.silo.tv.ui.navigation.shouldShowOn
import org.siloserver.silo.tv.ui.screens.livetv.closeOnTv
import org.siloserver.silo.tv.ui.screens.livetv.tvPlaybackRequest
import org.siloserver.silo.viewmodel.GuideUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvControlHandBackTest {
    private var now = 0L
    private val policy = TvControlHandBack { now }

    @Test
    fun onlyAnApprovedSwitchFromScheduledToLiveHandsBackThePhone() {
        val viewer = LiveViewer()
        val scheduled = TvChannel("1", "One", mode = "scheduled")
        val live = TvChannel("7", "Seven", mode = "live")
        var pending: (() -> Unit)? = null
        val request = viewer.tvPlaybackRequest(guard = { pending = it }) {
            assertEquals(live, viewer.channel)
            policy.takeControl(listOf("phone"))
        }
        fun select(station: TvChannel) {
            viewer.watch(station, GuideUiState(), request)
            requireNotNull(pending).invoke()
            pending = null
        }
        select(scheduled)
        viewer.watch(live, GuideUiState(), request)
        pending = null // Cancel the leave prompt.
        assertEquals(scheduled, viewer.channel)
        select(scheduled.copy(id = "3"))
        assertEquals(0L, policy.generation)
        select(live)
        assertEquals(1L, policy.generation)
        assertFalse(policy.reject("phone", passive = true, acceptedAt = 0L))
        assertTrue(policy.reject("phone", passive = false, acceptedAt = 0L))
        select(live.copy(id = "8"))
        select(scheduled)
        assertEquals(1L, policy.generation)
    }

    @Test
    fun anOpenChannelIsNeverCoveredByTheWaitingPhone() {
        val viewer = LiveViewer()
        val standby = TvSiloCastReceiver.StandbyState("Phone", "Server")
        val preparing = standby.copy(preparing = TvSiloCastReceiver.StandbyState.Preparing("Film"))
        val request = viewer.tvPlaybackRequest(guard = { it() }) { policy.takeControl(listOf("phone")) }
        val route = TvRoute.LiveTv.route
        assertTrue(standby.shouldShowOn(route, viewer))
        viewer.watch(TvChannel("1", "One", mode = "scheduled"), GuideUiState(), request)
        // A natural gap removes the registered player without navigating.
        viewer.scheduledStatus = StreamStatus(loading = false, failed = true)
        assertFalse(standby.shouldShowOn(route, viewer))
        // Switching to an empty station keeps the same viewer and controller.
        viewer.watch(TvChannel("8", "Eight", mode = "scheduled"), GuideUiState(), request)
        assertFalse(standby.shouldShowOn(route, viewer))
        assertEquals(0L, policy.generation)
        assertTrue(preparing.shouldShowOn(route, viewer))
        assertTrue(standby.shouldShowOn(TvRoute.Main.route, viewer))
        viewer.close() // A phone Stop lets its standby take over again.
        assertTrue(standby.shouldShowOn(route, viewer))
        viewer.watch(TvChannel("7", "Seven", mode = "live"), GuideUiState(), request)
        assertFalse(standby.shouldShowOn(route, viewer))
    }

    @Test
    fun localStopHandsBackBeforeClosingWhilePhoneStopKeepsControl() {
        val viewer = LiveViewer()
        val station = TvChannel("1", "Test", mode = "scheduled")
        viewer.watch(station, GuideUiState()) { it() }
        viewer.closeOnTv {
            assertEquals(station, viewer.channel)
            policy.takeControl(listOf("phone"))
        }
        assertNull(viewer.channel)
        assertTrue(policy.reject("phone", false, policy.generation))

        viewer.watch(station, GuideUiState()) { it() }
        viewer.close() // A phone Stop has already closed the player when a late TV exit arrives.
        viewer.closeOnTv { error("must keep the controller") }
        assertFalse(policy.reject("phone", false, policy.generation))
        viewer.watch(station.copy(mode = "live"), GuideUiState()) { it() }
        viewer.closeOnTv { policy.takeControl(listOf("phone")) }
        assertNull(viewer.channel)
        assertTrue(policy.reject("phone", false, policy.generation))
    }

    @Test
    fun backRejectsAnActiveHandshakeButKeepsSilentResumeEvenWithoutAnExistingController() {
        val beforeBack = policy.generation
        policy.takeControl(emptyList())
        assertFalse(policy.reject("silent", passive = true, beforeBack))
        assertTrue(policy.reject("active", passive = false, beforeBack))
        assertFalse(policy.reject("active", passive = false, policy.generation))
    }

    @Test
    fun missedGoodbyeAndLinkLostBeforeBackEachRejectOneActiveRetry() {
        policy.lost("roaming")
        now += 4_000
        policy.takeControl(listOf("unreachable"))
        assertFalse(policy.reject("other", false, policy.generation))
        for (phone in listOf("roaming", "unreachable")) {
            assertFalse(policy.reject(phone, true, policy.generation))
            assertTrue(policy.reject(phone, false, policy.generation))
            assertFalse(policy.reject(phone, false, policy.generation))
        }
    }
}
