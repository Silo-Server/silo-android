package org.siloserver.silo.common.remote

import org.siloserver.silo.common.remote.Standstill.Next
import org.siloserver.silo.common.remote.Standstill.State
import kotlin.test.Test
import kotlin.test.assertEquals

class StandstillTest {
    private val plays = Place("e1", grouped = true, leads = false, paused = false, silent = false, position = 100.0)
    private val jump = Line(500.0, 1_000)
    /** Where the group is for a player that was last heard at 100 s, one second into the test. */
    private val heard = Line(100.0, 1_000)

    private fun standstill(state: String) = Standstill().apply {
        look(plays, 0)
        look(plays, 1_000)
        when (state) {
            "waits" -> wait()
            "waits after a jump" -> wait(jump)
            "is silent" -> look(plays.copy(silent = true), 2_000)
        }
    }

    @Test fun everyStandstillEndsWhenItShould() {
        val alone = plays.copy(grouped = false)
        val leads = plays.copy(leads = true)
        val paused = plays.copy(paused = true)
        val next = plays.copy(title = "e2")
        val mounting = plays.copy(position = null)
        val silent = plays.copy(silent = true)
        val waits = State.Waiting(null)
        val waitsAfterJump = State.Waiting(jump)
        val isSilent = State.Silent(heard)
        // What the player was doing, what happens, what it does then, and what it is told.
        val table = listOf(
            Row("plays", "nothing", plays, State.No, Next.Nothing),
            Row("plays", "it loses its sound", silent, isSilent, Next.Nothing),
            Row("plays", "it loses its sound alone", silent.copy(grouped = false), State.No, Next.Nothing),
            Row("plays", "it loses its sound in a pause", silent.copy(paused = true), State.No, Next.Nothing),

            Row("waits", "nothing", plays, waits, Next.Nothing),
            Row("waits", "it leaves", alone, State.No, Next.LetGo),
            Row("waits", "it leads", leads, State.No, Next.LetGo),
            Row("waits", "a pause", paused, State.No, Next.LetGo),
            Row("waits", "another title", next, State.No, Next.LetGo),
            Row("waits", "another stream", mounting, waits, Next.Nothing),
            Row("waits", "it loses its sound", silent, isSilent, Next.LetGo),
            Row("waits after a jump", "another stream", mounting, waitsAfterJump, Next.Nothing),
            Row("waits after a jump", "it loses its sound", silent, State.Silent(jump), Next.LetGo),

            Row("is silent", "nothing", silent, isSilent, Next.Nothing),
            Row("is silent", "it leaves", silent.copy(grouped = false), State.No, Next.Nothing),
            Row("is silent", "it leads", silent.copy(leads = true), isSilent, Next.Nothing),
            Row("is silent", "a pause", paused, State.No, Next.Nothing),
            Row("is silent", "another title", silent.copy(title = "e2"), State.No, Next.Nothing),
            Row("is silent", "another stream", silent.copy(position = null), isSilent, Next.Nothing),
            Row("is silent", "its sound comes back", plays, State.No, Next.CatchUp(heard)),
            Row("is silent", "it leaves as its sound comes back", alone, State.No, Next.Nothing),
        )
        for (row in table) {
            val standstill = standstill(row.was)
            assertEquals(row.told, standstill.look(row.then, 3_000), "${row.was}, then ${row.event}: told")
            assertEquals(row.state, standstill.state, "${row.was}, then ${row.event}: state")
        }
    }

    private class Row(val was: String, val event: String, val then: Place, val state: State, val told: Next)

    @Test fun aSharedSeekMovesTheLineOfASilentPlayer() {
        val standstill = standstill("is silent").apply { jumped(jump) }
        assertEquals(State.Silent(jump), standstill.state)
        // It stands still for its own reason, which a correction must not replace.
        standstill.wait()
        standstill.letGo()
        assertEquals(State.Silent(jump), standstill.state)
    }

    @Test fun aPlayerThatWasPausedStartsItsLineWhereItStands() {
        val standstill = standstill("plays")
        standstill.look(plays.copy(paused = true, position = 100.0), 2_000)
        standstill.look(plays.copy(silent = true, position = 100.0), 60_000)
        assertEquals(State.Silent(Line(100.0, 60_000)), standstill.state, "the pause does not count as playing on")
    }
}
