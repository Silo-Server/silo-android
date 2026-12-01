package org.siloserver.silo.common.player

import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import org.siloserver.silo.common.player.backend.VideoPlaybackBackend

private const val REMOUNT_RETRY_MS = 1_000L

/**
 * Mounts the stream again while it keeps bitstreaming audio that the chosen
 * speed needs decoded (see [PlaybackSpeedAudioPolicy.needsRemount]).
 *
 * [presetsApplied]: presets asking for decoded audio are in force, so the sink
 * already refuses the bitstream and only the mounted stream still carries it.
 * [remount] returns whether it started a remount. The player refuses one while
 * a load, a recovery, or another mount is under way, so this tries again until
 * the stream decodes or the speed is back at 1x. Re-checks whenever a new
 * AudioTrack starts.
 */
@OptIn(UnstableApi::class)
@Composable
fun DecodedAudioRemountEffect(
    backend: VideoPlaybackBackend?,
    presetsApplied: Boolean,
    audioOutput: StateFlow<AudioOutput?>,
    remount: () -> Boolean,
) {
    val output by audioOutput.collectAsState()
    val currentRemount by rememberUpdatedState(remount)
    LaunchedEffect(backend, presetsApplied, output) {
        if (backend == null || !presetsApplied) return@LaunchedEffect
        while (backend.needsRemountForDecodedAudio()) {
            if (currentRemount()) return@LaunchedEffect
            delay(REMOUNT_RETRY_MS)
        }
    }
}
