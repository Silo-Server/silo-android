package org.siloserver.silo.common.livetv

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.siloserver.silo.common.player.ChannelDisplayMode
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel

/**
 * The TV's display mode while scheduled programs play, one for the whole channel screen. It goes back when the
 * viewer closes the channel or changes to a live one, when the channel can't play, and when the app is left.
 */
@Composable
fun rememberChannelDisplay(viewer: LiveViewer, scheduled: LiveTvChannelViewModel): ChannelDisplayMode {
    val activity = LocalContext.current as? Activity
    val display = remember(activity) { ChannelDisplayMode(activity) }
    LaunchedEffect(display, viewer, scheduled) {
        combine(snapshotFlow { viewer.channel }, scheduled.state) { channel, state ->
            when {
                channel == null -> 0L
                channel.mode == "live" -> PASSING_MS
                state.channelId != channel.id -> null
                else -> state.phase.displayWaitMs
            }
        }.distinctUntilChanged().collectLatest { waitMs ->
            if (waitMs == null) return@collectLatest
            delay(waitMs)
            display.giveBack()
        }
    }
    // Once the app is left, nothing is composed any more.
    LifecycleStartEffect(display) { onStopOrDispose { display.giveBack() } }
    return display
}

/** How long the mode stays. Null while a program plays, is on its way, or the channel waits for the next one. */
private val ChannelPhase.displayWaitMs: Long?
    get() = when (this) {
        ChannelPhase.Playing, ChannelPhase.Tuning, ChannelPhase.BetweenPrograms -> null
        is ChannelPhase.StartFailed -> if (retrying) RETRY_MS else PASSING_MS
        else -> PASSING_MS
    }

/** Quick presses pass a live channel on the way to the next scheduled one, and one refused at once comes back. */
private const val PASSING_MS = SETTLE_MS + 200L

/** The channel tries a start that failed again after five seconds. */
private const val RETRY_MS = 8_000L
