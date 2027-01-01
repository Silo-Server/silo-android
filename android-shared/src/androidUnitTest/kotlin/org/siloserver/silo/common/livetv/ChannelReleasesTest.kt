package org.siloserver.silo.common.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.repository.OpenProgram

/** Programs of a scheduled channel whose stop the server refuses, or never hears. */
@RunWith(RobolectricTestRunner::class)
class ChannelReleasesTest {
    private var now = 0L
    private val programs = MutableStateFlow<List<OpenProgram>>(emptyList())
    private val sentAgain = mutableListOf<String>()
    private val releases = ChannelReleases(LiveStreamCleanup { now }, programs, { sentAgain += it }, awaitStops = {}, now = { now })

    /** After a change of profile its stop can't be sent any more. Nothing else may wait for it for ever. */
    @Test fun aStopThatNeverGetsThroughIsNotWaitedForLongerThanTheServerCountsIt() = runTest {
        releases.opensScheduled("A")
        programs.value = listOf(OpenProgram("program", "session", stopAsked = true))
        assertFalse(releases.settled())
        assertEquals(listOf("program"), sentAgain)
        now = 89_000
        assertFalse(releases.settled())
        now = 90_000
        assertTrue(releases.settled())
        assertEquals(2, sentAgain.size)
    }

    @Test fun aProgramThatWasStoppedBeforeAnybodyLookedStillBelongsToItsChannel() = runTest {
        releases.opensScheduled("A")
        programs.value = listOf(OpenProgram("program", "session", stopAsked = true))
        releases.opensScheduled("B")
        assertFalse(releases.released("A"), "its stop was refused")
        assertTrue(releases.released("B"))
    }
}
