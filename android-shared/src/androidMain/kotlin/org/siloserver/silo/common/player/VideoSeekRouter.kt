package org.siloserver.silo.common.player

import java.util.concurrent.atomic.AtomicReference

/**
 * Hands video seeks from the media session (lock screen, notification,
 * headset, Bluetooth, Assistant) and picture-in-picture to the player screen
 * that owns playback. Its seek can ask the server for a new stream when the
 * target is outside the one playing, or ask a Watch Party's room.
 *
 * [SeekIntervalForwardingPlayer] keeps the seek within the playing stream when
 * no handler takes it. Handlers run on the session player's application thread
 * (main).
 */
class VideoSeekRouter {
    /** Both return true when they handled it. */
    interface Handler {
        /** [titleSeconds] is a position in the title. */
        fun seek(titleSeconds: Double): Boolean

        /**
         * Skips like the on-screen buttons, so quick presses add up even while
         * a new stream loads. An unhandled skip becomes a [seek].
         */
        fun skip(deltaSeconds: Double): Boolean
    }

    private val handler = AtomicReference<Handler?>(null)

    /** Installs [owner]; a later registration replaces an earlier one. */
    fun register(owner: Handler) {
        handler.set(owner)
    }

    /** Removes [owner] only if it is still the registered handler. */
    fun unregister(owner: Handler) {
        handler.compareAndSet(owner, null)
    }

    fun seek(titleSeconds: Double): Boolean = handler.get()?.seek(titleSeconds) ?: false

    fun skip(deltaSeconds: Double): Boolean = handler.get()?.skip(deltaSeconds) ?: false
}
