package org.siloserver.silo.tv.ui.screens.player

import androidx.media3.common.Player
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate

/**
 * The pause while another app is in front. After a short trip to Home Android
 * sends no ON_STOP, so the player is still there and goes on when Silo is back.
 * What the viewer paused stays paused.
 */
internal class TvAwayPause(private val gate: PlayWhenReadyReconciliationGate) {
    private var held = false

    fun leave(player: Player) {
        if (!player.playWhenReady) return
        held = true
        if (gate.requestProgrammaticChange(false)) player.pause()
    }

    fun comeBack(player: Player, pausedByViewer: Boolean) {
        if (held && !pausedByViewer && gate.requestProgrammaticChange(true)) player.play()
        held = false
    }
}
