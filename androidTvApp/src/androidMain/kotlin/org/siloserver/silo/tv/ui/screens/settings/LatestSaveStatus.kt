package org.siloserver.silo.tv.ui.screens.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Runs saves that can overlap and reports whether any setting's newest save
 * failed.
 *
 * Each [save] names the setting it writes. Starting a save clears that
 * setting's failure, and a failure counts only while its save is still that
 * setting's newest, so an older write that fails after a newer write of the
 * same setting can't show an error next to the newer value. Settings are
 * tracked apart: saving one never hides another's failure.
 */
internal class LatestSaveStatus<K : Any>(
    private val scope: CoroutineScope,
    private val onFailure: (Exception) -> Unit = {},
    private val setFailed: (Boolean) -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private val latest = HashMap<K, Long>()
    private val failed = HashSet<K>()

    /**
     * Saves [key] with [write]. When it succeeds it also overwrote every key in
     * [overwrites] (a reset of several settings), so their older saves and
     * failures stop counting.
     */
    fun save(key: K, overwrites: Set<K> = emptySet(), write: suspend () -> Unit) {
        val started = synchronized(lock) {
            generation++
            latest[key] = generation
            failed.remove(key)
            publish()
            generation
        }
        scope.launch {
            try {
                write()
                synchronized(lock) {
                    for (other in overwrites) {
                        if ((latest[other] ?: 0L) < started) {
                            latest[other] = started
                            failed.remove(other)
                        }
                    }
                    publish()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(e)
                synchronized(lock) {
                    if (latest[key] == started) {
                        failed.add(key)
                        publish()
                    }
                }
            }
        }
    }

    /**
     * [key] now holds what its saves meant to write, by some other route (a
     * failed reset whose values later edits restored), so its saves so far
     * stop counting and its failure clears.
     */
    fun settle(key: K) = synchronized(lock) {
        generation++
        latest[key] = generation
        if (failed.remove(key)) publish()
    }

    private fun publish() = setFailed(failed.isNotEmpty())
}
