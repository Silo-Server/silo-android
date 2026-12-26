package org.siloserver.silo.tv.ui.screens.player

import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.common.livetv.LiveRemoteAction
import org.siloserver.silo.common.livetv.LiveTransportAction
import org.siloserver.silo.common.livetv.liveRemoteAction
import org.siloserver.silo.common.livetv.liveTransportAction

class TvChannelKeysTest {
    @Test
    fun directionKeysBrowseWithoutRetuningAndLeaveVisibleControlsInCharge() {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)) {
            assertEquals(LiveRemoteAction.Channels, liveRemoteAction(key, 0, false))
            assertNull(liveRemoteAction(key, 0, true))
        }
        for (key in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER)) {
            assertEquals(LiveRemoteAction.Controls, liveRemoteAction(key, 0, false))
            assertNull(liveRemoteAction(key, 0, true))
        }
    }

    @Test
    fun mediaKeysActOnceAndNeverFallThroughToTheMediaSession() {
        for (paused in listOf(true, false)) {
            val commands = mapOf(
                KeyEvent.KEYCODE_MEDIA_STOP to LiveTransportAction.Stop,
                KeyEvent.KEYCODE_GUIDE to LiveTransportAction.Guide,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to LiveTransportAction.Toggle,
                KeyEvent.KEYCODE_MEDIA_PLAY to if (paused) LiveTransportAction.Toggle else LiveTransportAction.Consume,
                KeyEvent.KEYCODE_MEDIA_PAUSE to if (paused) LiveTransportAction.Consume else LiveTransportAction.Toggle,
            )
            for ((key, command) in commands) {
                assertEquals(command, liveTransportAction(key, KeyEvent.ACTION_DOWN, 0, paused))
                assertEquals(LiveTransportAction.Consume, liveTransportAction(key, KeyEvent.ACTION_DOWN, 1, paused))
                assertEquals(LiveTransportAction.Consume, liveTransportAction(key, KeyEvent.ACTION_UP, 0, paused))
            }
            assertNull(liveTransportAction(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_DOWN, 0, paused))
        }
    }

    @Test
    fun channelKeysActOncePerPress() {
        for (visible in listOf(true, false)) {
            assertEquals(LiveRemoteAction.Next, liveRemoteAction(KeyEvent.KEYCODE_CHANNEL_UP, 0, visible))
            assertEquals(LiveRemoteAction.Previous, liveRemoteAction(KeyEvent.KEYCODE_PAGE_DOWN, 0, visible))
            assertNull(liveRemoteAction(KeyEvent.KEYCODE_CHANNEL_UP, 1, visible))
            assertNull(liveRemoteAction(KeyEvent.KEYCODE_BACK, 0, visible))
        }
    }
}
