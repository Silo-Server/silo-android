package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.network.PlaybackRealtimeClient
import org.siloserver.silo.network.PlaybackRealtimeEvent
import org.siloserver.silo.playback.PlaybackAction
import org.siloserver.silo.playback.adminTransportNotice
import org.siloserver.silo.playback.decodeMarkersUpdate
import org.siloserver.silo.playback.decodePlaybackSubtitleReady
import org.siloserver.silo.playback.decodePlaybackSubtitleSyncUpdated
import org.siloserver.silo.playback.decodePlaybackSubtitleTimingChanged
import org.siloserver.silo.playback.decodePlaybackSubtitleTranslation
import org.siloserver.silo.playback.decidePlaybackAction
import org.siloserver.silo.playback.isTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Binds the per-session playback control socket to [TvPlayerViewModel] for the
 * lifetime of a player screen — the TV twin of the mobile PlaybackRealtimeController.
 * Reuses the shared client + decoder + dispatcher; sends hello on
 * [PlaybackRealtimeEvent.Opened] (R2), acks/results each command, and applies it
 * via the VM's remote-control surface. Socket loss never interrupts playback —
 * the loop reconnects with capped backoff.
 */
class TvPlaybackRealtimeController(
    private val sessionId: String,
    private val client: PlaybackRealtimeClient,
    private val viewModel: TvPlayerViewModel,
    private val scope: CoroutineScope,
    /**
     * Set while the player belongs to a Watch Party. Transport commands then
     * go through the room's permission decision instead of the player, and
     * Stop/terminate end only this device's engagement. Returns whether the
     * command was accepted.
     */
    private val roomTransport: ((PlaybackAction) -> Boolean)? = null,
    /** Sets the active player's volume (0..1); false when no player can take it. */
    private val setVolume: (Float) -> Boolean = { false },
) {
    private companion object {
        const val BACKOFF_START_MS = 2_000L
        const val BACKOFF_MAX_MS = 30_000L
        const val STATUS_COMPLETED = "completed"
        const val STATUS_REJECTED = "rejected"
    }

    fun start() {
        scope.launch {
            var backoff = BACKOFF_START_MS
            while (isActive) {
                try {
                    client.connect(sessionId).collect { event ->
                        when (event) {
                            is PlaybackRealtimeEvent.Opened -> {
                                client.sendHello(sessionId)
                                viewModel.reconcileMarkers(sessionId)
                            }
                            is PlaybackRealtimeEvent.Command -> handleCommand(event)
                            is PlaybackRealtimeEvent.ServerEvent -> handleServerEvent(event)
                            is PlaybackRealtimeEvent.Closed -> { /* fall through to reconnect */ }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e // screen left / sessionId changed — stop the loop
                } catch (_: Throwable) {
                    // A send failed during a close race etc. — reconnect, don't die.
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(BACKOFF_MAX_MS)
            }
        }
    }

    private suspend fun handleCommand(cmd: PlaybackRealtimeEvent.Command) {
        client.sendAck(sessionId, cmd.commandId)
        val action = decidePlaybackAction(cmd)
        val room = roomTransport
        if (room != null && action.isTransport) {
            // The room is authoritative for transport: an admin command is one
            // more input, decided by this membership's permissions.
            if (action is PlaybackAction.Stop) {
                // Result first: leaving tears the screen down.
                client.sendResult(sessionId, cmd.commandId, STATUS_COMPLETED)
                room(action)
            } else {
                val accepted = room(action)
                client.sendResult(sessionId, cmd.commandId, if (accepted) STATUS_COMPLETED else STATUS_REJECTED)
            }
            return
        }
        // A party player with no room route yet must not let transport through.
        val gated = action.isTransport && viewModel.inWatchParty
        // Volume is applied up front so the result reports whether a player took it.
        val volumeApplied = (action as? PlaybackAction.SetVolume)?.let { setVolume(it.volume) }
        val status = if (action is PlaybackAction.Reject || gated || volumeApplied == false) {
            STATUS_REJECTED
        } else {
            STATUS_COMPLETED
        }
        // Result BEFORE applying — a Stop tears the screen down (cancelling this
        // coroutine), so applying first could drop the result.
        client.sendResult(sessionId, cmd.commandId, status)
        if (gated) return
        applyAction(action)
        adminTransportNotice(cmd, action, paused = viewModel.uiState.value.isPaused)?.let(viewModel::showRemoteNotice)
    }

    private fun applyAction(action: PlaybackAction) {
        when (action) {
            is PlaybackAction.Pause -> viewModel.remotePause()
            is PlaybackAction.Unpause -> viewModel.remoteUnpause()
            is PlaybackAction.TogglePlayPause -> viewModel.remoteTogglePlayPause()
            is PlaybackAction.SeekTo -> viewModel.remoteSeek(action.positionSeconds)
            is PlaybackAction.ShowMessage -> viewModel.showRemoteNotice(action.notice)
            is PlaybackAction.Stop -> viewModel.remoteStop(action.notice)
            is PlaybackAction.SetAudioTrack -> viewModel.remoteSelectAudio(action.index)
            is PlaybackAction.SetSubtitleTrack -> viewModel.remoteSelectSubtitle(action.index)
            is PlaybackAction.SetVolume, // applied before the result
            is PlaybackAction.Ignore, is PlaybackAction.Reject -> Unit
        }
    }

    private suspend fun handleServerEvent(event: PlaybackRealtimeEvent.ServerEvent) {
        when (event.name) {
            "subtitle_ready" -> viewModel.applySubtitleReady(decodePlaybackSubtitleReady(event))
            "subtitle_timing_changed" ->
                viewModel.applySubtitleTimingChanged(decodePlaybackSubtitleTimingChanged(event))
            "subtitle_sync_updated" ->
                viewModel.applySubtitleSyncUpdated(decodePlaybackSubtitleSyncUpdated(event))
            "subtitle_translation_started", "subtitle_translation_cues" ->
                decodePlaybackSubtitleTranslation(event)?.let(viewModel::applySubtitleTranslation)
            "markers_updated" -> viewModel.applyMarkersUpdate(decodeMarkersUpdate(event))
            // chapter_thumbnail_ready: no scrubber-thumbnail UI yet → nothing to update.
            else -> { /* ignore */ }
        }
    }
}
