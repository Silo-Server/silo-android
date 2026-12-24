package org.siloserver.silo.common.remote

/** A picture that was at [position] at [since] and played on. */
internal data class Line(val position: Double, val since: Long) {
    fun at(now: Long) = position + (now - since) / 1_000.0
}

/** What the group and the player say at one moment. */
internal data class Place(
    val title: String?,
    val grouped: Boolean,
    val leads: Boolean,
    val paused: Boolean,
    /** The device took its sound away. */
    val silent: Boolean,
    val position: Double?,
)

/**
 * Why a group's player stands still although nobody paused it, and when that is over.
 *
 * |                        | [State.Waiting] for its leader | [State.Silent]             |
 * | ---------------------- | ------------------------------ | -------------------------- |
 * | leaves the group       | over                           | over                       |
 * | the group pauses       | over                           | over                       |
 * | another title          | over                           | over                       |
 * | starts to lead         | over                           | goes on                    |
 * | another stream         | goes on                        | goes on                    |
 * | loses its sound        | becomes silent                 | goes on                    |
 * | gets its sound back    |                                | over, and it catches up    |
 *
 * A player without a group is never in either state. It only ever says where it really is.
 */
internal class Standstill {
    sealed interface State {
        data object No : State
        /** This app holds the picture. [jump] is where the group went, when it waits after a shared seek. */
        data class Waiting(val jump: Line?) : State
        /** The others play on along [line]. They go by what this screen says, so it says that. */
        data class Silent(val line: Line) : State
    }

    /** What the player has to do now. */
    sealed interface Next {
        data object Nothing : Next
        /** Stop holding the picture. */
        data object LetGo : Next
        data class CatchUp(val line: Line) : Next
    }

    var state: State = State.No
        private set
    /** Where the group is while this player is silent. */
    val silentLine get() = (state as? State.Silent)?.line
    /** Where the group jumped while this player waits a little further on. */
    val waitsAfter get() = (state as? State.Waiting)?.jump
    private var title: String? = null
    /** The last look at which it played along. */
    private var heard: Line? = null

    fun wait(jump: Line? = null) {
        if (state !is State.Silent) state = State.Waiting(jump)
    }

    fun letGo() {
        if (state is State.Waiting) state = State.No
    }

    /** The group went to [line], with or without this player. */
    fun jumped(line: Line) {
        if (state is State.Silent) state = State.Silent(line)
    }

    /** The group paused. The player is told where to stand, so nothing is left to catch up with. */
    fun paused() {
        state = State.No
        heard = null
    }

    fun look(here: Place, now: Long): Next {
        val was = state
        if (!here.grouped || here.paused || here.title != title) {
            title = here.title
            paused()
            return if (was is State.Waiting) Next.LetGo else Next.Nothing
        }
        if (here.silent) {
            if (was is State.Silent) return Next.Nothing
            val jump = (was as? State.Waiting)?.jump
            state = State.Silent(jump ?: heard ?: here.position?.let { Line(it, now) } ?: return Next.Nothing)
            return if (was is State.Waiting) Next.LetGo else Next.Nothing
        }
        if (was is State.Waiting && !here.leads) return Next.Nothing
        state = State.No
        heard = here.position?.let { Line(it, now) }
        return when (was) {
            is State.Silent -> Next.CatchUp(was.line)
            is State.Waiting -> Next.LetGo
            State.No -> Next.Nothing
        }
    }
}
