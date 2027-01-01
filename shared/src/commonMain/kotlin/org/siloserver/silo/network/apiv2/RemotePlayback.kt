package org.siloserver.silo.network.apiv2

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val REMOTE_DEVICES = "remote_devices_v1"
const val REMOTE_MOVE = "playback_move_v1"
const val REMOTE_GROUP = "playback_group_v1"

/** A title can start on a screen that only has the app open. */
const val REMOTE_LAUNCH = "playback_launch_v1"

/** The server takes the moment a position was read, so the network's delay stays out of it. */
const val REMOTE_SAMPLE_TIME = "remote_sample_time_v1"

/** This TV can refuse a `start` by itself, so an added TV is not asked first. */
const val REMOTE_DIRECT_START = "direct_start"

/** TV channels can move, play in several rooms and be controlled like titles. */
const val REMOTE_CHANNELS = "remote_channels_v1"

/** This device can play channels from commands. */
const val REMOTE_PLAYS_CHANNELS = "channels"

@Serializable
data class RemotePresence(
    val name: String,
    val platform: String,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("content_id") val contentId: String? = null,
    /** The channel that plays here. [sessionId] is its viewing then, and there is no title, position or track. */
    @SerialName("channel_id") val channelId: String? = null,
    val position: Double? = null,
    /** When [position] was read, in server time. Only for a server that offers [REMOTE_SAMPLE_TIME]. */
    @SerialName("sampled_at_ms") val sampledAtMs: Long? = null,
    val paused: Boolean? = null,
    @SerialName("audio_track_id") val audioTrackId: String? = null,
    @SerialName("subtitle_track_id") val subtitleTrackId: String? = null,
    @SerialName("subtitles_off") val subtitlesOff: Boolean? = null,
    val revision: Long = 0,
    @SerialName("wait_ms") val waitMs: Int = 0,
    val features: List<String>? = null,
)

@Serializable
data class RemoteDevice(
    val id: String,
    val name: String,
    val platform: String,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("content_id") val contentId: String? = null,
    @SerialName("file_id") val fileId: String? = null,
    val position: Double = 0.0,
    val paused: Boolean = false,
    @SerialName("group_id") val groupId: String? = null,
    val leader: Boolean = false,
    /** It can play channels from commands. */
    val channels: Boolean = false,
    @SerialName("channel_id") val channelId: String? = null,
    @SerialName("channel_name") val channelName: String? = null,
    @SerialName("channel_number") val channelNumber: String? = null,
) {
    /** What it plays. Two screens with the same one play the same thing. */
    val playingId get() = channelId ?: contentId

    /** "5 News", as the guide names it. */
    val channelTitle get() = channelId?.let { listOfNotNull(channelNumber, channelName).joinToString(" ") }

    /** A sync reports source time at the snapshot, up to one long poll before the tap. */
    fun jumpPosition(deltaSeconds: Int, elapsedMs: Long): Double {
        val elapsed = if (paused) 0.0 else elapsedMs.coerceAtLeast(0L) / 1_000.0
        return (position + elapsed + deltaSeconds).coerceAtLeast(0.0)
    }

    val idle get() = sessionId == null && playingId == null && groupId == null
    val isTv get() = platform == "tvos" || platform == "android_tv" || platform == "roku"
}

@Serializable
data class RemoteGroup(
    val id: String,
    val name: String,
    @SerialName("device_ids") val deviceIds: List<String>,
)

@Serializable
data class RemoteOperation(
    val id: String,
    val action: String,
    @SerialName("source_id") val sourceId: String? = null,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("target_ids") val targetIds: List<String>? = null,
    val position: Double? = null,
    val name: String? = null,
    @SerialName("group_id") val groupId: String? = null,
    /** What a `launch` starts. Every other action is about something that plays already. */
    @SerialName("content_id") val contentId: String? = null,
    @SerialName("file_id") val fileId: String? = null,
    @SerialName("audio_track_id") val audioTrackId: String? = null,
    @SerialName("subtitle_track_id") val subtitleTrackId: String? = null,
    @SerialName("subtitles_off") val subtitlesOff: Boolean? = null,
    /** What a `launch` starts instead of a title, or a `tune` changes to. */
    @SerialName("channel_id") val channelId: String? = null,
) {
    val playingId get() = channelId ?: contentId
}

@Serializable
data class RemoteReceipt(
    val id: String,
    val action: String,
    val status: String,
    val reason: String? = null,
    /** The requested screens that did not start, by name. Set even when others did. */
    val skipped: List<String>? = null,
)

@Serializable
data class RemoteResponse(
    @SerialName("command_id") val commandId: String,
    val result: String,
    val position: Double? = null,
    @SerialName("sampled_at_ms") val sampledAtMs: Long? = null,
    @SerialName("session_id") val sessionId: String? = null,
    /** Why a channel did not start. */
    val reason: String? = null,
)

@Serializable
data class RemoteSnapshot(
    @SerialName("self_id") val selfId: String,
    val revision: Long,
    @SerialName("server_ms") val serverMs: Long,
    val devices: List<RemoteDevice>,
    val groups: List<RemoteGroup> = emptyList(),
    val commands: List<RemoteCommand> = emptyList(),
    val operations: List<RemoteReceipt> = emptyList(),
) {
    /** Preserve display order, but control the leader even when the picker opened on a follower. */
    fun controlSources(session: String?): List<RemoteDevice> {
        val active = devices.filter { it.sessionId != null }
        val leaders = active.filter { it.groupId != null && it.leader }.associateBy { it.groupId }
        return active.filter { session == null || it.sessionId == session }
            .distinctBy { it.groupId ?: it.id }
            .map { leaders[it.groupId] ?: it }
    }

    /** The screen a shared control names: the leader of a group, or the one screen that plays alone. */
    fun leaderOf(source: RemoteDevice): RemoteDevice? = devices.find {
        it.sessionId != null && if (source.groupId == null) it.id == source.id else it.leader && it.groupId == source.groupId
    }

    val self get() = devices.firstOrNull { it.id == selfId }

    /** The screens that play together with [source], itself included. */
    fun roomsWith(source: RemoteDevice): Set<String> =
        devices.filter { it.id == source.id || source.groupId != null && it.groupId == source.groupId }.mapTo(hashSetOf(source.id)) { it.id }
}

data class RemoteStart(
    val commandId: String,
    val attempt: String,
    val contentId: String,
    val fileId: Int,
    val position: Double,
    val paused: Boolean,
    val audio: Int?,
    val subtitle: Int?,
    val sourceName: String? = null,
    /**
     * The viewer picked [subtitle] on the title's page. A moved title names the track that
     * was playing, whoever chose it, so that one is not known to be a pick.
     */
    val subtitlePicked: Boolean = false,
    /** The rest of the group already plays this title, so this player is cued to come in beside it. */
    val joining: Boolean = false,
    /** Episodes this screen has played in a row with nobody touching it, this one included. */
    val autoAdvances: Int = 0,
)

/** Report a failed start this long before the server gives up, so it can still restore the source. */
private const val START_REPORT_MARGIN_MS = 5_000L

private val attemptUuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

@Serializable
data class RemoteCommand(
    val id: String,
    @SerialName("operation_id") val operationId: String,
    @SerialName("operation_action") val operationAction: String? = null,
    val action: String,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("content_id") val contentId: String? = null,
    @SerialName("file_id") val fileId: String? = null,
    @SerialName("playback_attempt_id") val playbackAttemptId: String? = null,
    val position: Double? = null,
    val paused: Boolean = false,
    @SerialName("audio_track_id") val audioTrackId: String? = null,
    @SerialName("subtitle_track_id") val subtitleTrackId: String? = null,
    @SerialName("subtitles_off") val subtitlesOff: Boolean = false,
    @SerialName("execute_at_ms") val executeAtMs: Long? = null,
    @SerialName("expires_at_ms") val expiresAtMs: Long? = null,
    @SerialName("source_name") val sourceName: String? = null,
    /** The device whose viewer asks for this, for as long as it stays signed in. Not its id in the roster. */
    @SerialName("requested_by") val requestedBy: String? = null,
    @SerialName("requested_by_name") val requestedByName: String? = null,
    /** Set on every command for a channel. */
    @SerialName("channel_id") val channelId: String? = null,
) {
    fun remainingMs(nowMs: Long): Long = expiresAtMs?.let { (it - nowMs).coerceAtLeast(0) } ?: 0

    /** The server sends these when another member of the group moved on to the next episode. */
    val followsEpisode get() = operationAction == "next"

    /** The rest of the group keeps playing while this screen's player mounts. */
    val joinsGroup get() = followsEpisode || operationAction == "add"

    fun startBudgetMs(nowMs: Long): Long = (remainingMs(nowMs) - START_REPORT_MARGIN_MS).coerceAtLeast(0)

    /** Only a group has a source that continues to advance while the player mounts. */
    fun projectedPosition(receivedMs: Long, nowMs: Long): Double? {
        val start = position ?: return null
        if (paused || !joinsGroup) return start
        return start + (nowMs - receivedMs).coerceAtLeast(0L) / 1_000.0
    }

    /** The viewing this screen has on [channelId] once it follows the command. */
    val nextViewing get() = playbackAttemptId?.takeIf(attemptUuid::matches)

    fun playbackStart(): RemoteStart? {
        if (action != "start" && action != "restore") return null
        val attempt = playbackAttemptId?.takeIf(attemptUuid::matches) ?: return null
        val item = contentId?.takeIf { it.isNotBlank() } ?: return null
        val file = fileId?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val seconds = position?.takeIf { it.isFinite() && it >= 0 } ?: return null
        fun ordinal(id: String, kind: String): Int? {
            val index = id.substringAfterLast(':').toIntOrNull() ?: return null
            return index.takeIf { it >= 0 && id == "file:$file:$kind:$it" }
        }
        val audio = audioTrackId?.let { ordinal(it, "audio") ?: return null }
        val subtitle = subtitleTrackId?.let { ordinal(it, "subtitle") ?: return null }
        if (subtitlesOff && subtitle != null) return null
        return RemoteStart(
            id, attempt, item, file, seconds, paused, audio, if (subtitlesOff) -1 else subtitle, sourceName,
            subtitlePicked = operationAction == "launch",
            joining = joinsGroup,
        )
    }
}
