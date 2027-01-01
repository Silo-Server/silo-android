package org.siloserver.silo.common.remote

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.siloserver.silo.network.apiv2.RemotePresence

/** The channel this screen shows, as the other devices hear of it. [viewing] stands in for the session of a title. */
data class RemoteChannel(val viewing: String, val channelId: String, val paused: Boolean) {
    /** A channel plays at live, so it has no title, position or track. */
    fun presence(base: RemotePresence) = base.copy(sessionId = viewing, channelId = channelId, paused = paused)
}

/**
 * Another device opens [channelId] here. Its viewing gets the ID the server gave it. [isWanted] is asked right
 * before the player is touched: the server may have taken it back, or given up on it.
 */
class RemoteChannelStart(val viewing: String, val channelId: String, val isWanted: () -> Boolean) {
    sealed interface End {
        /** The picture is there. */
        data object Shown : End

        /** Nothing of it is left. A channel that played before is back. */
        data class Refused(val reason: String?) : End
    }

    private val ended = MutableStateFlow<End?>(null)
    val end: StateFlow<End?> = ended.asStateFlow()

    /** Only the first end counts. */
    fun end(end: End) { ended.compareAndSet(null, end) }
}

/** Which viewing of a channel the server may still count a stream for. Called on Main. */
interface RemoteChannelReleases {
    fun isOpen(viewing: String): Boolean

    /** Tries to have every stream of [viewing] stopped. True once the server has confirmed that none is left. */
    suspend fun released(viewing: String): Boolean
}

/** Where no channel plays there is nothing to free. */
internal object NoReleases : RemoteChannelReleases {
    override fun isOpen(viewing: String) = false
    override suspend fun released(viewing: String) = true
}

/** Live TV on this device, while its screen is there. Called on Main. */
interface RemoteChannelPlayer {
    /** The viewing on its way to the screen, or else the one on it. */
    val viewing: String?

    /**
     * Takes the place of whatever Live TV opens, which ends at once. What it shows stays until [start] has its
     * picture, or for good.
     */
    fun open(start: RemoteChannelStart)

    /** Nobody waits for [start] any more. The channel before comes back, or nothing is left. Then [start] ends. */
    fun giveUp(start: RemoteChannelStart)

    fun setPlaying(playing: Boolean)

    /** Plays at live. */
    fun goLive()

    /** Closes the channel, or the one that opens. Its streams are freed after that. */
    suspend fun stop()
}

/** The account has no stream left for the channel. */
internal const val STREAM_LIMIT_REACHED = "stream_limit_reached"

/** This profile can't play the channel, or nothing comes from its source. */
internal const val CHANNEL_UNAVAILABLE = "channel_unavailable"
