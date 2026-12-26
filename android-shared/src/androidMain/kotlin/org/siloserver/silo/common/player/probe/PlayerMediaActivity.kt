package org.siloserver.silo.common.player.probe

import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.player.ActivePlayerHolder

/**
 * Whether local media is playing or loading, for the bandwidth probe's
 * "never while media plays or starts" rule.
 *
 * Read from the process's one Media3 player ([ActivePlayerHolder]), which
 * plays every local video and audiobook on phone and TV, so one signal covers
 * every player screen. Active while the player loads ([Player.isLoading]: a
 * start, a seek, or a paused player still filling its buffer) or intends to
 * play with media ready or buffering. A paused player with a full buffer
 * leaves the link alone and does not count. A live channel has a player of its
 * own and reports to [LiveStreamActivity].
 *
 * [scope] must run on the main thread, where the player lives.
 */
class PlayerMediaActivity(holder: ActivePlayerHolder, live: LiveStreamActivity, scope: CoroutineScope) {
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = combine(_active, live.streams) { media, streams -> media || streams.isNotEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        scope.launch {
            holder.player.collectLatest { player ->
                if (player == null) {
                    _active.value = false
                    return@collectLatest
                }
                val listener = object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        _active.value = player.usesMediaLink()
                    }
                }
                player.addListener(listener)
                _active.value = player.usesMediaLink()
                try {
                    awaitCancellation()
                } finally {
                    player.removeListener(listener)
                }
            }
        }
    }
}

/** The live channels that open or play now. One that is paused or stopped is not among them. */
class LiveStreamActivity {
    internal val streams = MutableStateFlow(emptySet<Any>())

    fun report(player: Any, opensOrPlays: Boolean) =
        streams.update { if (opensOrPlays) it + player else it - player }
}

/** Whether this player is moving media over the network, or about to. */
internal fun Player.usesMediaLink(): Boolean =
    isLoading || (playWhenReady && (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY))
