package org.siloserver.silo.network.apiv2

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import org.siloserver.silo.network.SiloJson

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
        assertEquals(16.25, join.copy(operationAction = "next").projectedPosition(10_000L, 10_750L))
        assertEquals(listOf(true, true, false), listOf("add", "next", "move").map { join.copy(operationAction = it).playbackStart()?.joining })
        assertEquals(0L, join.remainingMs(21_000L))
        assertEquals(1_000L, join.remainingMs(20_000L))
        assertEquals(0L, join.remainingMs(22_000L))
        assertEquals(6_000L, join.startBudgetMs(10_000L), "a failed start is reported before the server gives up")
        assertEquals(0L, join.startBudgetMs(17_000L))
    }

    @Test
    fun aNewerServerCannotBreakTheRoster() {
        val snapshot = SiloJson.decodeFromString<RemoteSnapshot>("""{
          "self_id":"a","revision":9,"server_ms":4,"mood":"calm","groups":[],
          "devices":[{"id":"a","name":"A","platform":"holodeck","leader":false,"position":0,"paused":false,"rooms":2}],
          "commands":[{"id":"c","operation_id":"o","operation_action":"teleport","action":"dance","expires_at_ms":5}],
          "operations":[
            {"id":"o","action":"teleport","status":"thinking","reason":"why"},
            {"id":"p","action":"add","status":"completed","skipped":["Bedroom"]}
          ]}""")
        assertEquals("dance", snapshot.commands.single().action)
        assertEquals(listOf(null, listOf("Bedroom")), snapshot.operations.map { it.skipped })
    }

    /** The server's own fixture, `remote_sync_channel.json`. */
    @Test
    fun aDeviceOnAChannelHasNoTitle() {
        val device = SiloJson.decodeFromString<RemoteSnapshot>("""{
          "self_id": "11111111-1111-4111-8111-111111111111", "revision": 1, "server_ms": 1800000000000,
          "devices": [{
            "id": "11111111-1111-4111-8111-111111111111", "name": "Office", "platform": "tvos", "leader": false,
            "channels": true, "channel_name": "News", "channel_number": "5",
            "session_id": "44444444-4444-4444-8444-444444444444", "channel_id": "ch-5", "position": 0, "paused": false
          }],
          "groups": [], "commands": [], "operations": []
        }""").devices.single()
        assertEquals(listOf("ch-5", "ch-5", "5 News"), listOf(device.channelId, device.playingId, device.channelTitle))
        assertNull(device.contentId)
        assertEquals(listOf(false, true), listOf(device.idle, device.channels))
    }

    @Test
    fun aJumpFromAnyMemberUsesTheLeaderAtTapTime() {
        val follower = RemoteDevice("a", "A", "roku", "first", groupId = "rooms", position = 11.0)
        val leader = follower.copy(id = "z", sessionId = "current", position = 24.0, leader = true)
        val solo = follower.copy(id = "solo", sessionId = "separate", groupId = null)
        val roster = RemoteSnapshot("a", 2, 4_000, listOf(follower, solo, leader))
        assertEquals(listOf(leader, solo), roster.controlSources(null))
        assertEquals(leader, roster.controlSources("first").single())
        assertEquals(leader, roster.leaderOf(follower))
        assertEquals(solo, roster.leaderOf(solo))
        assertEquals(22.5, leader.jumpPosition(-10, elapsedMs = 8_500))
        assertEquals(54.0, leader.copy(paused = true).jumpPosition(30, elapsedMs = 8_500))
        assertEquals(0.0, leader.copy(position = 0.0).jumpPosition(-10, elapsedMs = 150))
    }
}
