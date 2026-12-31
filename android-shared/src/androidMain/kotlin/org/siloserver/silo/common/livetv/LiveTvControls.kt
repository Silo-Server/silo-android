package org.siloserver.silo.common.livetv

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.model.livetv.TvChannel

/** Where the TV's controls take focus when they open. */
enum class LiveControlsEntry { Pause, Channels, Info, Subtitles, Audio, WhereLeft }

/**
 * What the player's screen and the TV app's own controls over it tell each
 * other. The screen owns the remote, the TV app owns what is drawn.
 */
@Stable
class LiveControlsLink {
    /** A menu or a card's panel has the remote. The controls stay, and Up and Down are its own. */
    var modal by mutableStateOf(false)

    /** A place on the timeline waits for OK. */
    var picking by mutableStateOf(false)

    /** A row has focus, and the timeline crosses the middle of the screen. */
    var rowsOpen by mutableStateOf(false)

    /** Full Info stands alone over the picture. */
    var covered by mutableStateOf(false)

    /** How far up from the bottom the controls reach, for subtitles to stay above. */
    var reachPx by mutableIntStateOf(0)

    /** Whether focus has arrived in the controls. A press before that would be lost. */
    var hasFocus: (() -> Boolean)? = null

    /** Left or Right came that early, and counts from where focus is about to land. */
    var onEarlySideways: ((right: Boolean) -> Unit)? = null

    /** OK came that early: it presses the button focus is about to land on. False when that is Pause. */
    var onEarlySelect: (() -> Boolean)? = null

    /** Up or Down was tapped while the controls show. */
    var onVertical: ((up: Boolean) -> Unit)? = null

    /** Back, one level at a time. False when only the controls themselves are left. */
    var onBack: (() -> Boolean)? = null

    /** A held Left or Right runs along the channel, over the bare picture. Only OK or Back ends it. */
    var isRunning: (() -> Boolean)? = null

    /** Left or Right was held over the picture, or tapped while that runs, which changes its speed. */
    var onRun: ((forward: Boolean, held: Boolean) -> Unit)? = null

    /** The run is over: go where it is, or stay. */
    var onRunEnds: ((goThere: Boolean) -> Unit)? = null

    /** The channel list is about to open, and leads back here. */
    var onListOpens: (() -> Unit)? = null

    var entry by mutableStateOf(LiveControlsEntry.Pause)
        private set
    var entryNonce by mutableIntStateOf(0)
        private set

    fun open(at: LiveControlsEntry) {
        entry = at
        entryNonce++
    }
}

/** What the TV app draws over a channel. */
class LiveTvControls(
    val station: TvChannel,
    val status: StreamStatus,
    val program: OnNowProgram?,
    val next: OnNowProgram?,
    /** The program's title, or what stands in for one. */
    val title: String,
    /** The server's clock, by the quarter minute. */
    val now: Long,
    val serverNow: () -> Long,
    val format: LiveTvFormat,
    /** The controls show. False leaves the picture alone. */
    val visible: Boolean,
    /** The channel names itself at the top while it tunes and for a moment after. */
    val banner: Boolean,
    /** The channel list stands beside the picture. */
    val listOpen: Boolean,
    /** Counts the skips. Over the bare picture they show the timeline for a moment. */
    val skips: Int,
    /** Why the last skip went nowhere. */
    val limit: LiveSkipLimit?,
    val link: LiveControlsLink,
    val actions: LiveTvActions,
)

/** What the TV app's channel list needs from the screen it stands on. */
class LiveTvList(
    val station: TvChannel,
    val now: Long,
    val format: LiveTvFormat,
    val onPick: (TvChannel) -> Unit,
    val onClose: () -> Unit,
)

/** Where the TV's channel list stands: on the left, with the picture shrunk beside it. */
object LiveTvListMetrics {
    val Rail = 56.dp
    val WideRail = 200.dp
    val Column = 334.dp
    val Width = Rail + Column

    /** Room for the tip over the picture. */
    val PictureTop = 48.dp
}

class LiveTvActions(
    val playPause: () -> Unit,
    /** Quick skips go together. Each is counted, with what stopped it, in [LiveTvControls.skips]. */
    val skip: (seconds: Double) -> Unit,
    val span: () -> LiveSpan?,
    val seekTo: (Double) -> Unit,
    val goLive: () -> Unit,
    val watch: (TvChannel) -> Unit,
    /** Opens the channel list. From a row's card it opens in the row's part of the lineup, and leads back to the picture. */
    val openList: (LiveListChoice?, at: String?) -> Unit,
    val hide: () -> Unit,
    /** Keeps the controls up. */
    val interact: () -> Unit,
)
