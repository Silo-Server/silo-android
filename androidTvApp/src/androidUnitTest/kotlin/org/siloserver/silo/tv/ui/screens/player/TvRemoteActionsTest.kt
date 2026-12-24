package org.siloserver.silo.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.siloserver.silo.cast.SiloCastContextAction

class TvRemoteActionsTest {
    @Test fun onlyAnAcceptedPressRetiresThePromptAndOnlyForThatPresentation() {
        val actions = TvRemoteActions()
        val name = SiloCastContextAction.SkipIntro
        var calls = 0
        var allowed = false
        fun offer(seconds: Int) = actions.update(name, true, seconds) {
            calls++
            allowed
        }
        actions.select("episode", "first")
        offer(3)
        val id = actions.visible("episode", "first").single().id
        assertTrue(actions.visible("episode", "second").isEmpty())
        assertFalse(actions.consume(id, "episode", "old"))
        assertFalse(actions.consume(id, "episode", "first"))
        offer(2)
        assertEquals(id, actions.visible("episode", "first").single().id)
        allowed = true
        assertTrue(actions.consume(id, "episode", "first"))
        offer(1)
        assertFalse(actions.consume(id, "episode", "first"))
        assertEquals(2, calls)
        actions.update(name, false, null) { false }
        offer(3)
        assertNotEquals(id, actions.visible("episode", "first").single().id)
        actions.select("episode", "second")
        offer(2)
        assertFalse(actions.consume(id, "episode", "second"))
    }
}
