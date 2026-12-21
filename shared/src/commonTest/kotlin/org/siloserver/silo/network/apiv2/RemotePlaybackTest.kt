package org.siloserver.silo.network.apiv2

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json

class RemotePlaybackTest {
    private val incoming = """{
      "id":"start-1","operation_id":"move-7","action":"start",
      "playback_attempt_id":"9ccb15e1-9437-4a7e-b070-9c8cc3e5042b","file_id":"42",
      "content_id":"movie-1","position":0,"paused":true,
      "audio_track_id":"file:42:audio:1","subtitle_track_id":"file:42:subtitle:0"
    }"""

    @Test
    fun pausedAtZeroUsesTheAssignedAttemptAndExactTrackIdentities() {
        val command = Json.decodeFromString<RemoteCommand>(incoming)
        val launch = checkNotNull(command.playbackStart())
        assertEquals(0.0, launch.position)
        assertEquals(true, launch.paused)
        assertEquals("9ccb15e1-9437-4a7e-b070-9c8cc3e5042b", launch.attempt)
        assertEquals(1, launch.audio)
        assertEquals(0, launch.subtitle)
        assertNull(command.copy(subtitleTrackId = "file:43:subtitle:0").playbackStart())
        assertNull(command.copy(audioTrackId = "file:42:subtitle:1").playbackStart())
        assertNull(command.copy(playbackAttemptId = null).playbackStart())
        assertNull(command.copy(position = -1.0).playbackStart())
        assertEquals(-1, command.copy(subtitleTrackId = null, subtitlesOff = true).playbackStart()?.subtitle)
    }

    @Test
    fun schedulesOnlyLiveCommandsAndProjectsLatePlayingJoins() {
        val join = Json.decodeFromString<RemoteCommand>(incoming).copy(
            operationAction = "add", expiresAtMs = 21_000L, position = 15.5, paused = false,
        )
        assertEquals(16.25, join.projectedPosition(10_000L, 10_750L))
        assertEquals(15.5, join.copy(paused = true).projectedPosition(10_000L, 10_750L))
        assertEquals(15.5, join.copy(operationAction = "move").projectedPosition(10_000L, 10_750L))
        assertEquals(0L, join.remainingMs(21_000L))
        assertEquals(1_000L, join.remainingMs(20_000L))
        assertEquals(0L, join.remainingMs(22_000L))
    }

    @Test
    fun aJumpFromAnyMemberUsesTheLeaderAtTapTime() {
        val follower = RemoteDevice("a", "A", "roku", "first", groupId = "rooms", position = 11.0)
        val leader = follower.copy(id = "z", sessionId = "current", position = 24.0, leader = true)
        val solo = follower.copy(id = "solo", sessionId = "separate", groupId = null)
        val roster = RemoteSnapshot("a", 2, 4_000, listOf(follower, solo, leader))
        assertEquals(listOf(leader, solo), roster.controlSources(null))
        assertEquals(leader, roster.controlSources("first").single())
        assertEquals(22.5, leader.jumpPosition(-10, elapsedMs = 8_500))
        assertEquals(54.0, leader.copy(paused = true).jumpPosition(30, elapsedMs = 8_500))
        assertEquals(0.0, leader.copy(position = 0.0).jumpPosition(-10, elapsedMs = 150))
    }

    @Test
    fun allTvsOnlyIncludesIdleReceiversAndNeverAddsAPhone() {
        fun screen(id: String, platform: String = "android_tv", session: String? = null) =
            RemoteDevice(id, id, platform, sessionId = session)
        val roster = RemoteSnapshot(
            "self", 7, 300,
            listOf(screen("self"), screen("bedroom"), screen("busy", session = "playing"),
                screen("phone", "android"), screen("bedroom"), screen("living", "tvos"), screen("study", "roku")),
        )
        assertEquals(listOf("bedroom", "living", "study"), roster.availableTvs().map { it.id })
    }
}
