@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.android.ui.screens.audiobook

import android.content.ComponentName
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.LocalActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import org.siloserver.silo.audiobook.audiobookChapterLabel
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.player.ActivePlayerHolder
import org.siloserver.silo.common.player.SiloPlaybackService
import org.siloserver.silo.common.player.chapterPlaying
import org.siloserver.silo.common.player.mediaMetadata

/**
 * Connects [session]'s player view model to the shared playback service for
 * as long as the session runs. It has no UI: the app shell keeps it composed while
 * the session is active, so playback continues whether the full player or the
 * mini player is showing.
 *
 * The view model publishes the stream, pause intent,
 * speed and seeks; this applies them to a [MediaController] and reports the
 * engine's state back. The service's one player also plays video, so a single
 * MediaSession owns foreground audio at any time.
 */
@Composable
fun AudiobookPlaybackBridge(session: ActiveAudiobook) {
    val owner = LocalAudiobookSession.current
    val viewModel = session.player
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val activity = LocalActivity.current

    var controller by remember { mutableStateOf<MediaController?>(null) }
    // The engine is shared with video and with later books, so the bridge
    // reads and commands it only while it holds this session's item.
    fun Player.holdsBook(): Boolean = currentMediaItem?.mediaId == viewModel.mediaId
    fun bookController(): MediaController? = controller?.takeIf { it.holdsBook() }
    // The controller sees the book as the lock screen does, in whole-book time
    // (SeekIntervalForwardingPlayer). The loaded file's own time, and seeks in
    // it, go to the engine.
    val activePlayer: ActivePlayerHolder = koinInject()
    fun bookEngine(): Player? = activePlayer.player.value?.takeIf { it.holdsBook() }
    val chapterIndex by viewModel.currentChapterIndex.collectAsState()
    val chapterName = state.chapterPlaying(chapterIndex)?.let { audiobookChapterLabel(chapterIndex, it.title).text() }
    val metadata = state.mediaMetadata(chapterIndex, chapterName)
    DisposableEffect(context) {
        val token = SessionToken(context, ComponentName(context, SiloPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener(
            {
                if (future.isDone && !future.isCancelled) {
                    controller = runCatching { future.get() }.getOrNull()
                }
            },
            MoreExecutors.directExecutor(),
        )
        onDispose {
            controller?.let { c ->
                // A recreated activity picks the session up again, so the book
                // keeps playing through it. Otherwise the session has ended:
                // clear the engine, unless something else has already loaded into it.
                if (activity?.isChangingConfigurations != true && c.holdsBook()) {
                    runCatching { c.pause(); c.stop(); c.clearMediaItems() }
                }
                c.release()
            }
            controller = null
            if (!future.isDone) future.cancel(true)
        }
    }

    // Wire the stream URL into Media3 once both the controller and the
    // metadata have resolved. The MediaItem is rebuilt when streamUrl changes
    // (a multi-part book moving to its next part). Resume-on-open is applied
    // here too: if the VM resolved a saved position, start the item there.
    LaunchedEffect(controller, state.streamUrl) {
        val c = controller ?: return@LaunchedEffect
        val url = viewModel.uiState.value.streamUrl ?: return@LaunchedEffect
        // Prepare each distinct stream exactly once. The effect can re-run with
        // the same url (e.g. the controller rebinding); without this guard the
        // second pass — after the resume position was already consumed — would
        // setMediaItem with startMs=0 and reset the book back to 0:00.
        // stop() clears active synchronously. A pending stream or controller
        // can still arrive before Compose disposes this bridge.
        if (owner?.active?.value !== session) return@LaunchedEffect
        if (url == session.preparedUrl && c.holdsBook()) return@LaunchedEffect
        val mediaItem = MediaItem.Builder()
            .setUri(url)
            .setMediaId(viewModel.mediaId)
            .setMediaMetadata(metadata)
            .build()
        // Apply the resume position as the media item's start position rather
        // than a post-prepare seekTo: a seek issued before the timeline window
        // is known gets dropped, leaving the book at 0:00. setMediaItem with a
        // start position is honored once the source prepares.
        val resume = viewModel.resumePositionSeconds.value
        val startMs = ((resume ?: 0.0).coerceAtLeast(0.0) * 1000).toLong()
        c.setMediaItem(mediaItem, startMs)
        c.prepare()
        if (resume != null && resume > 0) viewModel.consumeResumePosition()
        // The view model's pause intent decides, not the mount: a chapter picked
        // while paused can load another file, and the book stays paused there.
        c.playWhenReady = !viewModel.uiState.value.isPaused
        session.preparedUrl = url
    }

    // Name the chapter as it changes. Only the metadata is new, so the engine
    // keeps playing the stream it has.
    LaunchedEffect(controller, metadata, session.preparedUrl) {
        val engine = bookEngine() ?: return@LaunchedEffect
        val item = engine.currentMediaItem ?: return@LaunchedEffect
        if (item.localConfiguration?.uri?.toString() != state.streamUrl || item.mediaMetadata == metadata) {
            return@LaunchedEffect
        }
        engine.replaceMediaItem(engine.currentMediaItemIndex, item.buildUpon().setMediaMetadata(metadata).build())
    }

    // Flush position on every pause so a process kill loses at most a couple
    // of seconds. Periodic save inside the VM covers the in-flight case.
    LaunchedEffect(controller, state.isPaused) {
        if (state.isPaused) viewModel.flushPosition()
    }

    // Listener bridge — Player state changes go back into the VM so the UI
    // is always a function of Media3's truth.
    DisposableEffect(controller) {
        val c = controller
        if (c == null) {
            onDispose { }
        } else {
            // Events from anything else in the engine (a video, a later book) are not this book's.
            val listener = object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (c.holdsBook()) viewModel.onPlayingChanged(isPlaying)
                }

                // Pause intent — distinct from transient buffering. Without
                // this a seek's rebuffer would latch the book paused.
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (c.holdsBook()) viewModel.onPauseStateChanged(!playWhenReady)
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    if (c.holdsBook()) viewModel.onPlayerError(error)
                }
            }
            c.addListener(listener)
            onDispose { runCatching { c.removeListener(listener) } }
        }
    }

    // Position poller — MediaController doesn't push position updates;
    // sample at 4Hz which is smooth enough for an audiobook slider. The
    // current stream URI rides along so the VM can tie cross-part settle
    // to stream identity, not just engine time.
    LaunchedEffect(controller) {
        while (true) {
            bookEngine()?.let { c ->
                viewModel.onPositionChanged(
                    c.currentPosition / 1000.0,
                    c.currentMediaItem?.localConfiguration?.uri?.toString(),
                    isLoaded = c.playbackState == Player.STATE_READY || c.playbackState == Player.STATE_ENDED,
                )
            }
            delay(250)
        }
    }

    // The settings below are keyed on the loaded stream too, so any
    // held back because the engine didn't hold the book yet apply once it does.

    // Mirror play/pause intent into the controller.
    LaunchedEffect(controller, state.isPaused, session.preparedUrl) {
        bookController()?.playWhenReady = !state.isPaused
    }

    // Apply speed when the user changes it.
    LaunchedEffect(controller, state.playbackSpeed, session.preparedUrl) {
        bookController()?.playbackParameters = PlaybackParameters(state.playbackSpeed)
    }
}
