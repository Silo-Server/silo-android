package org.siloserver.silo.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.siloserver.silo.common.diagnostics.DiagnosticsLifecycleLogger
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.profiles.ProfileAwayTracker

/** Silo's two windows: the app, and the video player's own. */
internal enum class SiloWindow { App, Player }

/**
 * Silo is in use while the app or its video player is started. Android starts
 * the next one before it stops the last, so moving between them never counts
 * as leaving. The process lifecycle reports leaving 0.7 seconds late, too late
 * for a Profile Selection that asks every time. Main thread only.
 *
 * Its [lifecycle] is that of both windows together: started while either is,
 * a small video included, and resumed while the viewer can use either.
 */
internal class SiloPresence(
    private val awayTracker: ProfileAwayTracker,
    private val reachabilityMonitor: ServerReachabilityMonitor,
) : LifecycleOwner {
    private var started = 0
    private var resumed = 0
    private var handingOver = false

    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    private val _front = MutableStateFlow(SiloWindow.App)

    /** The window the viewer used last. What may show only once in Silo shows there. */
    val front: StateFlow<SiloWindow> = _front.asStateFlow()

    fun onStart() {
        if (started++ == 0) {
            DiagnosticsLifecycleLogger.state("foreground")
            awayTracker.onForeground()
            reachabilityMonitor.startForeground()
        }
        update()
    }

    fun onResume(window: SiloWindow) {
        resumed++
        handingOver = false
        _front.value = window
        update()
    }

    /** [handsOver]: the window closes, and Silo's other one resumes in a moment. */
    fun onPause(handsOver: Boolean = false) {
        resumed--
        handingOver = handsOver
        update()
    }

    /** A recreation for a configuration change is not leaving Silo. */
    fun onStop(isChangingConfigurations: Boolean) {
        handingOver = false
        if (--started == 0) {
            DiagnosticsLifecycleLogger.state("background")
            if (!isChangingConfigurations) awayTracker.onBackground()
            reachabilityMonitor.stopForeground()
        }
        update()
    }

    private fun update() {
        registry.currentState = when {
            started == 0 -> Lifecycle.State.CREATED
            resumed > 0 || handingOver -> Lifecycle.State.RESUMED
            else -> Lifecycle.State.STARTED
        }
    }
}
