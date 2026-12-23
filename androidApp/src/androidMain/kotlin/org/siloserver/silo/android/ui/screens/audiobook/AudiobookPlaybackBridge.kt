@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.android.ui.screens.audiobook

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.siloserver.silo.common.player.AudiobookPlayerUiState
import org.siloserver.silo.common.player.SiloPlaybackService

/**
 * Connects [session]'s player view model to the shared playback service from
 * the moment the session starts until [close]. It needs no screen, so playback
 * is the same whether the full player, the mini player, a car or nothing shows it.
 *
 * The view model publishes the stream, pause intent, speed and seeks; this
 * applies them to a [MediaController] and reports the engine's state back. The
 * service's one player also plays video, so a single MediaSession owns
 * foreground audio at any time.
 *
 * Main thread only: a [MediaController] belongs to the thread that built it.
 */
class AudiobookPlaybackBridge(context: Context, session: ActiveAudiobook) : AutoCloseable {
    private val viewModel = session.player
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connecting = MediaController.Builder(
        context,
        SessionToken(context, ComponentName(context, SiloPlaybackService::class.java)),
    ).buildAsync()
    private var controller: MediaController? = null

    /**
     * The stream loaded into the engine. Each is prepared once: loading it again
     * after the resume position was used would restart the part from 0:00.
     * Settings and seeks wait for it, so any asked for before the book loaded
     * still apply.
     */
    private val prepared = MutableStateFlow<String?>(null)

    // The engine is shared with video and with later books, so the bridge
    // reads and commands it only while it holds this session's item.
    private fun Player.holdsBook(): Boolean = currentMediaItem?.mediaId == viewModel.mediaId

    // Events from anything else in the engine (a video, a later book) are not this book's.
    private val listener = object : Player.Listener {
        private fun ifBook(report: () -> Unit) {
            if (controller?.holdsBook() == true) report()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) = ifBook { viewModel.onPlayingChanged(isPlaying) }

        // Pause intent, distinct from transient buffering. Without this a
        // seek's rebuffer would latch the book paused.
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) =
            ifBook { viewModel.onPauseStateChanged(!playWhenReady) }

        override fun onPlayerError(error: PlaybackException) = ifBook { viewModel.onPlayerError(error) }
    }

    init {
        connecting.addListener(
            {
                if (connecting.isDone && !connecting.isCancelled) {
                    runCatching { connecting.get() }.getOrNull()?.let(::attach)
                }
            },
            MoreExecutors.directExecutor(),
        )
    }

    private fun attach(c: MediaController) {
        controller = c
        c.addListener(listener)
        // A multi-part book moves to its next part by publishing another URL.
        scope.launch { state { it.streamUrl }.filterNotNull().collect { load(c, it) } }
        // Flush on every pause so a process kill loses at most a couple of
        // seconds. The view model's periodic save covers the rest.
        scope.launch { state { it.isPaused }.collect { if (it) viewModel.flushPosition() } }
        applyWhenLoaded(state { it.isPaused }) { c.playWhenReady = !it }
        applyWhenLoaded(state { it.playbackSpeed }) { c.playbackParameters = PlaybackParameters(it) }
        applyWhenLoaded(viewModel.pendingSeekToSeconds) { seconds ->
            if (seconds != null) {
                c.seekTo((seconds * 1000).toLong())
                viewModel.consumePendingSeek()
            }
        }
        // MediaController doesn't push position updates; 4 Hz is smooth enough
        // for an audiobook slider. The stream URI rides along so the view model
        // can tie a part change to the stream, not just the engine's time.
        scope.launch {
            while (true) {
                if (c.holdsBook()) {
                    viewModel.onPositionChanged(
                        c.currentPosition / 1000.0,
                        c.currentMediaItem?.localConfiguration?.uri?.toString(),
                        isLoaded = c.playbackState == Player.STATE_READY || c.playbackState == Player.STATE_ENDED,
                    )
                }
                delay(250)
            }
        }
    }

    private fun <T> state(value: (AudiobookPlayerUiState) -> T) = viewModel.uiState.map(value).distinctUntilChanged()

    /** Applies each value, and the latest again once a stream has loaded, while the engine holds the book. */
    private fun <T> applyWhenLoaded(values: Flow<T>, apply: (T) -> Unit) {
        scope.launch {
            combine(values, prepared) { value, _ -> value }
                .collectLatest { if (controller?.holdsBook() == true) apply(it) }
        }
    }

    private fun load(c: MediaController, url: String) {
        if (url == prepared.value && c.holdsBook()) return
        val state = viewModel.uiState.value
        val metadata = MediaMetadata.Builder()
            // Tags the item so session seeks (headset, lock screen) use the
            // audiobook intervals rather than the video ones.
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .setTitle(state.title)
            .setArtist(state.author ?: state.narrator)
            .setArtworkUri(state.coverUrl?.takeIf { it.isNotBlank() }?.let(Uri::parse))
            .build()
        // The resume position is the item's start position rather than a seek
        // after prepare: a seek issued before the timeline is known is dropped.
        val resume = viewModel.resumePositionSeconds.value
        c.setMediaItem(
            MediaItem.Builder().setUri(url).setMediaId(viewModel.mediaId).setMediaMetadata(metadata).build(),
            ((resume ?: 0.0).coerceAtLeast(0.0) * 1000).toLong(),
        )
        c.prepare()
        if (resume != null && resume > 0) viewModel.consumeResumePosition()
        // The view model's pause intent decides, not the mount: a chapter picked
        // while paused can load another file, and the book stays paused there.
        c.playWhenReady = !viewModel.uiState.value.isPaused
        prepared.value = url
    }

    /** Ends the connection and clears the engine, unless something else has already loaded into it. */
    override fun close() {
        scope.cancel()
        controller?.let { c ->
            c.removeListener(listener)
            if (c.holdsBook()) runCatching { c.pause(); c.stop(); c.clearMediaItems() }
            c.release()
        }
        controller = null
        if (!connecting.isDone) connecting.cancel(true)
    }
}
