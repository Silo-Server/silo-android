package org.siloserver.silo.playback

import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.network.PlaybackCommandNames
import org.siloserver.silo.network.PlaybackRealtimeEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackCommandDispatchTest {
    private fun cmd(name: String, payload: String) =
        PlaybackRealtimeEvent.Command("c1", "s1", name, Json.parseToJsonElement(payload).jsonObject)

    @Test fun seekReadsPositionSeconds() {
        assertEquals(PlaybackAction.SeekTo(42.5), decidePlaybackAction(cmd("seek", """{"position_seconds":42.5}""")))
    }

    @Test fun quotedNumberSeekIsRejected() {
        assertEquals(PlaybackAction.Reject, decidePlaybackAction(cmd("seek", """{"position_seconds":"42"}""")))
    }

    @Test fun setVolumeReadsVolumeOrLevel() {
        assertEquals(PlaybackAction.SetVolume(0.25f), decidePlaybackAction(cmd("set_volume", """{"volume":0.25}""")))
        assertEquals(PlaybackAction.SetVolume(0f), decidePlaybackAction(cmd("set_volume", """{"level":0}""")))
        assertEquals(PlaybackAction.SetVolume(1f), decidePlaybackAction(cmd("set_volume", """{"volume":1}""")))
    }

    @Test fun malformedOrOutOfRangeSetVolumeIsRejected() {
        for (payload in listOf("""{}""", """{"volume":"0.5"}""", """{"volume":1.5}""", """{"level":-0.1}""")) {
            assertEquals(PlaybackAction.Reject, decidePlaybackAction(cmd("set_volume", payload)), payload)
        }
    }

    @Test fun setVolumeIsAdvertised() {
        assertTrue(PlaybackCommandNames.SetVolume in PlaybackCommandNames.Supported)
    }

    @Test fun transportActionsAreFlaggedForWatchTogetherGating() {
        assertTrue(PlaybackAction.Pause.isTransport)
        assertTrue(PlaybackAction.Unpause.isTransport)
        assertTrue(PlaybackAction.TogglePlayPause.isTransport)
        assertTrue(PlaybackAction.SeekTo(1.0).isTransport)
        assertTrue(PlaybackAction.Stop().isTransport)
        // Informational / no-op actions are NOT transport (allowed during WT).
        assertFalse(PlaybackAction.ShowMessage(RemoteCommandNotice(UiText.Raw("t"), UiText.Raw("hi"), 8)).isTransport)
        assertFalse(PlaybackAction.Ignore.isTransport)
        assertFalse(PlaybackAction.Reject.isTransport)
        // Track selection is per-client → NOT transport (allowed during WT).
        assertFalse(PlaybackAction.SetAudioTrack(0).isTransport)
        assertFalse(PlaybackAction.SetSubtitleTrack(-1).isTransport)
        assertFalse(PlaybackAction.SetVolume(0.5f).isTransport)
    }
}
