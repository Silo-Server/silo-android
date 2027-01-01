package org.siloserver.silo.tv.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.tv.ui.navigation.TvRoute
import org.siloserver.silo.tv.ui.navigation.shouldShowOn
import org.siloserver.silo.tv.ui.screens.livetv.closeOnTv
import org.siloserver.silo.viewmodel.GuideUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvControlHandBackTest {
    private var now = 0L
    private val policy = TvControlHandBack { now }

    @Test
    fun anOpenChannelIsNeverCoveredByTheWaitingPhone() {
        val viewer = LiveViewer()
        val standby = TvSiloCastReceiver.StandbyState("Phone", "Server")
        val preparing = standby.copy(preparing = TvSiloCastReceiver.StandbyState.Preparing("Film"))
        val request: (() -> Unit) -> Unit = { it() }
        val route = TvRoute.LiveTv.route
        assertTrue(standby.shouldShowOn(route, viewer))
        viewer.watch(TvChannel("1", "One", mode = "scheduled"), GuideUiState(), request)
        // A natural gap removes the registered player without navigating.
        viewer.scheduledStatus = StreamStatus(loading = false, failed = true)
        assertFalse(standby.shouldShowOn(route, viewer))
        // Switching to an empty station keeps the same viewer and controller.
        viewer.watch(TvChannel("8", "Eight", mode = "scheduled"), GuideUiState(), request)
        assertFalse(standby.shouldShowOn(route, viewer))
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
