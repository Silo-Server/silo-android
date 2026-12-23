package org.siloserver.silo.common.player

import org.siloserver.silo.model.settings.SeekDirection
import java.util.concurrent.atomic.AtomicReference

/**
 * Hands seeks on an audiobook item from the media session (lock screen,
 * notification, headset, Bluetooth) to the audiobook player that owns
 * playback, so they move through the whole book like the in-app controls.
 *
 * A multi-part book plays one file at a time; a file-local seek stops at the
 * part boundary, while the audiobook view model's `seekBy` loads the part that
 * contains the target. [SeekIntervalForwardingPlayer] consults this router
 * first and keeps the file-local seek when no handler is registered.
 *
 * Handlers run on the session player's application thread (main).
 */
class AudiobookSeekRouter {
    /** All return true when they handled it. */
    interface Handler {
        /** By the listener's own interval. */
        fun seek(direction: SeekDirection): Boolean

        /** From where the book is going, so quick presses add up. */
        fun skip(deltaSeconds: Double): Boolean

        /** [bookSeconds] is a position in the whole book, in any of its files. */
        fun seekTo(bookSeconds: Double): Boolean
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

    fun seek(direction: SeekDirection): Boolean = handler.get()?.seek(direction) ?: false

    fun skip(deltaSeconds: Double): Boolean = handler.get()?.skip(deltaSeconds) ?: false

    fun seekTo(bookSeconds: Double): Boolean = handler.get()?.seekTo(bookSeconds) ?: false
}
