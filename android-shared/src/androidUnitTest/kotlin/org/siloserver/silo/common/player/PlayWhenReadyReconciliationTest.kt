package org.siloserver.silo.common.player

import androidx.media3.common.Player
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayWhenReadyReconciliationTest {
    @Test
    fun `programmatic room synchronization is consumed instead of rebroadcast`() {
        val gate = PlayWhenReadyReconciliationGate()
        assertTrue(gate.requestProgrammaticChange(false))

        assertFalse(
            gate.onPlayWhenReadyChanged(
                false,
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            ).shouldReconcile,
        )
        assertTrue(
            gate.onPlayWhenReadyChanged(
                true,
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            ).shouldReconcile,
        )
    }

    @Test
    fun `rapid programmatic pause resume preserves ordered callback provenance`() {
        val gate = PlayWhenReadyReconciliationGate()
        assertTrue(gate.requestProgrammaticChange(false))
        assertFalse(gate.requestProgrammaticChange(true))

        val pause = gate.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        assertFalse(pause.shouldReconcile)
        assertEquals(true, pause.followUpProgrammaticValue)
        val play = gate.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        assertFalse(play.shouldReconcile)
        assertNull(play.followUpProgrammaticValue)
    }

    @Test
    fun `dropped callback expires instead of swallowing a later user command`() {
        var nowMs = 0L
        val gate = PlayWhenReadyReconciliationGate(nowMs = { nowMs })
        gate.requestProgrammaticChange(false)
        nowMs = 2_001L

        assertTrue(
            gate.onPlayWhenReadyChanged(
                false,
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            ).shouldReconcile,
        )
    }
}
