package org.siloserver.silo.playback

import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.network.PlaybackCommandNames
import org.siloserver.silo.network.PlaybackRealtimeEvent
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

private const val ISSUED_BY_ADMIN = "admin"

private val PlaybackRealtimeEvent.Command.isFromAdmin: Boolean
    get() = issuedBy?.trim().equals(ISSUED_BY_ADMIN, ignoreCase = true)

/** What the player tells the viewer about a remote command: [title] above [text], for [seconds]. */
data class RemoteCommandNotice(val title: UiText, val text: UiText, val seconds: Int)

/** A resolved player action for a remote command. [Reject] → result status "rejected". */
sealed interface PlaybackAction {
    data object Pause : PlaybackAction
    data object Unpause : PlaybackAction
    data object TogglePlayPause : PlaybackAction
    data class SeekTo(val positionSeconds: Double) : PlaybackAction
    data class ShowMessage(val notice: RemoteCommandNotice) : PlaybackAction
    /** [notice] tells the viewer why playback ended; set only when an administrator stopped it. */
    data class Stop(val notice: UiText? = null) : PlaybackAction
    /** Re-select the audio track at this UI-list index (== the server's audio_track_index). */
    data class SetAudioTrack(val index: Int) : PlaybackAction
    /** Re-select the subtitle track at this index; -1 disables subtitles. */
    data class SetSubtitleTrack(val index: Int) : PlaybackAction
    /** Set the player's own output volume, 0 (silent) to 1 (full). */
    data class SetVolume(val volume: Float) : PlaybackAction
    data object Ignore : PlaybackAction
    data object Reject : PlaybackAction
}

/**
 * True for actions that drive the player's transport. These are gated while a
 * Watch Together room is active (the room is authoritative for transport, so an
 * admin command must not desync members); informational actions like
 * [PlaybackAction.ShowMessage] are not transport and are always allowed.
 */
val PlaybackAction.isTransport: Boolean
    get() = this is PlaybackAction.Pause ||
        this is PlaybackAction.Unpause ||
        this is PlaybackAction.TogglePlayPause ||
        this is PlaybackAction.SeekTo ||
        this is PlaybackAction.Stop

/**
 * Pure mapping from a realtime command to a player action. Unsupported or
 * malformed commands map to [PlaybackAction.Reject]; informational commands we
 * accept but do nothing about map to [PlaybackAction.Ignore].
 */
fun decidePlaybackAction(command: PlaybackRealtimeEvent.Command): PlaybackAction {
    // Numeric tokens only: a quoted number ("42") or a non-finite value is NOT
    // a valid position — reject rather than silently seek somewhere wrong.
    fun double(key: String): Double? =
        (command.payload[key] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.doubleOrNull
            ?.takeIf { it.isFinite() }
    fun text(key: String): UiText? =
        (command.payload[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }
            ?.let { UiText.Raw(it.content) }
    // Integer tokens only: a quoted number is NOT a valid index.
    fun int(key: String): Int? =
        (command.payload[key] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.intOrNull
    // Only an administrator's stop explains itself, preferring the admin's own
    // message when the command carries one (as Apple and web do).
    fun adminNotice(default: SharedString): UiText? =
        if (command.isFromAdmin) text("message") ?: UiText.Key(default) else null

    return when (command.name) {
        PlaybackCommandNames.Pause -> PlaybackAction.Pause
        PlaybackCommandNames.Unpause -> PlaybackAction.Unpause
        PlaybackCommandNames.PlayPause -> PlaybackAction.TogglePlayPause
        PlaybackCommandNames.Seek ->
            // R3: the issuer may send any of these spellings.
            (double("position_seconds") ?: double("position") ?: double("seconds"))
                ?.let { PlaybackAction.SeekTo(it) } ?: PlaybackAction.Reject
        PlaybackCommandNames.DisplayMessage -> {
            val defaultTitle =
                if (command.isFromAdmin) SharedString.PlayerAdminMessageTitle else SharedString.PlayerServerMessageTitle
            PlaybackAction.ShowMessage(
                RemoteCommandNotice(
                    title = text("title") ?: UiText.Key(defaultTitle),
                    text = text("message") ?: UiText.Key(SharedString.PlayerServerMessage),
                    seconds = if (command.isFromAdmin) 10 else 8,
                ),
            )
        }
        PlaybackCommandNames.Stop -> PlaybackAction.Stop(adminNotice(SharedString.PlayerAdminStopped))
        PlaybackCommandNames.Terminate -> PlaybackAction.Stop(adminNotice(SharedString.PlayerAdminEnded))
        PlaybackCommandNames.SetAudioTrack ->
            // The server's convention for "set audio by index" elsewhere is
            // `audio_track_index`; accept a bare `index` alias too.
            (int("audio_track_index") ?: int("index"))
                ?.let { PlaybackAction.SetAudioTrack(it) } ?: PlaybackAction.Reject
        PlaybackCommandNames.SetSubtitleTrack ->
            // `subtitle_track_index` (server convention) or `index`; -1 = off.
            (int("subtitle_track_index") ?: int("index"))
                ?.let { PlaybackAction.SetSubtitleTrack(it) } ?: PlaybackAction.Reject
        PlaybackCommandNames.SetVolume ->
            // `volume` (0..1) or a `level` alias; out of range is rejected
            // rather than clamped to a level the issuer didn't ask for.
            (double("volume") ?: double("level"))
                ?.takeIf { it in 0.0..1.0 }
                ?.let { PlaybackAction.SetVolume(it.toFloat()) } ?: PlaybackAction.Reject
        // Informational broadcasts we accept but take no client action on.
        PlaybackCommandNames.ServerRestarting,
        PlaybackCommandNames.ServerShuttingDown -> PlaybackAction.Ignore
        // Everything we don't advertise (incl. play_media) is rejected rather
        // than silently no-op'd.
        else -> PlaybackAction.Reject
    }
}

/**
 * Tells the viewer that an administrator paused, resumed or moved their
 * playback; null for anyone else's command, such as their own remote. [paused]
 * is the player's state once [action] was applied, which names a toggle.
 */
fun adminTransportNotice(
    command: PlaybackRealtimeEvent.Command,
    action: PlaybackAction,
    paused: Boolean,
): RemoteCommandNotice? {
    if (!command.isFromAdmin) return null
    fun notice(title: SharedString, text: SharedString, seconds: Int) =
        RemoteCommandNotice(UiText.Key(title), UiText.Key(text), seconds)
    val leftPaused = when (action) {
        PlaybackAction.Pause -> true
        PlaybackAction.Unpause -> false
        PlaybackAction.TogglePlayPause -> paused
        is PlaybackAction.SeekTo ->
            return notice(SharedString.PlayerAdminSeekedTitle, SharedString.PlayerAdminSeeked, seconds = 5)
        else -> return null
    }
    return if (leftPaused) {
        notice(SharedString.PlayerAdminPausedTitle, SharedString.PlayerAdminPaused, seconds = 6)
    } else {
        notice(SharedString.PlayerAdminResumedTitle, SharedString.PlayerAdminResumed, seconds = 6)
    }
}
