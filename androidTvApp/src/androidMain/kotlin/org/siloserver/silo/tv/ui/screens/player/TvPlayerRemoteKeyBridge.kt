package org.siloserver.silo.tv.ui.screens.player

import android.view.KeyEvent
import org.siloserver.silo.common.player.DisplayModeSwitchGuard

/**
 * Activity-level escape hatch for player remote keys when an AndroidView-backed
 * PlayerView has focus and Compose onPreviewKeyEvent does not see the first
 * D-pad event. The library player or the Live TV destination owns it.
 */
internal object TvPlayerRemoteKeyBridge {
    private var handler: ((KeyEvent) -> Boolean)? = null

    fun install(handler: (KeyEvent) -> Boolean, inWatchParty: Boolean) {
        // A room owns transport commands, including during a mode switch.
        DisplayModeSwitchGuard.setSoloPlaybackActive(!inWatchParty)
        this.handler = handler
    }

    fun clear(handler: (KeyEvent) -> Boolean) {
        if (this.handler === handler) {
            DisplayModeSwitchGuard.setSoloPlaybackActive(false)
            this.handler = null
        }
    }

    fun dispatch(event: KeyEvent): Boolean = handler?.invoke(event) == true
}
