package org.siloserver.silo.common.direct

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.direct.Intent

/**
 * Keeps the direct path up while the app is open. The coordinator holds it
 * while the app is in the foreground and Direct is usable for the account,
 * and releases it otherwise; then the bundle decides when its engine parks.
 * A start that finds the path up does not wait for it.
 */
interface DirectPathPresence {
    /** The app is open and Direct is usable through [client]: keep its path up. Holding again, or for another client, moves the hold. */
    fun hold(client: DirectClient)

    /** The app is no longer open, or Direct no longer usable. */
    fun release()
}

/**
 * The [DirectPathPresence] for a bundle with no call for it: it reports
 * intents again on a timer, well inside the time each keeps the engine up.
 * In the bundle (shunpike v0.2.2, `device/internal/warm`) a `play` intent
 * holds the engine for 30 s and each one extends that; a `detail` intent
 * holds it for 60 s, is not extended by a repeat inside that time, and
 * outlasts the open of a regular plan, which ends a `play`'s hold. Every
 * [everyMs] both go out, so the engine does not park between rounds, nor
 * when a regular plan opens unless that lands in the few seconds after a
 * `detail` hold lapsed. A repeat records no failure and changes no advice;
 * without a ticket it asks for one no more often than the bundle's
 * enrollment back-off allows.
 *
 * Nothing else in the app re-reports intents. When the bundle gets a call
 * for this, it replaces this class.
 */
internal class RepeatedIntentPresence(
    private val scope: CoroutineScope,
    private val everyMs: Long = EVERY_MS,
) : DirectPathPresence {
    private var held: DirectClient? = null
    private var timer: Job? = null

    override fun hold(client: DirectClient) {
        if (held === client && timer?.isActive == true) return
        timer?.cancel()
        held = client
        timer = scope.launch {
            while (true) {
                runCatching {
                    client.noteIntent(Intent.DETAIL)
                    client.noteIntent(Intent.PLAY)
                }
                delay(everyMs)
            }
        }
    }

    override fun release() {
        timer?.cancel()
        timer = null
        held = null
    }

    companion object {
        /** A third of the bundle's 30 s hold for a `play` intent. */
        const val EVERY_MS = 10_000L
    }
}
