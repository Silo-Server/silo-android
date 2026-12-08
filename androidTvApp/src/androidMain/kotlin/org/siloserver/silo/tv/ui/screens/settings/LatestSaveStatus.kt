package org.siloserver.silo.tv.ui.screens.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs saves that can overlap and reports whether the newest one failed.
 *
 * Each [save] clears the failure when it starts. A failure counts only while
 * its save is still the newest, so an older write that fails after a newer
 * one started or succeeded can't show an error next to the newer value.
 */
internal class LatestSaveStatus(
    private val scope: CoroutineScope,
    private val onFailure: (Exception) -> Unit = {},
    private val setFailed: (Boolean) -> Unit,
) {
    private val latest = AtomicLong()

    fun save(write: suspend () -> Unit) {
        val generation = latest.incrementAndGet()
        setFailed(false)
        scope.launch {
            try {
                write()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(e)
                if (latest.get() == generation) setFailed(true)
            }
        }
    }
}
