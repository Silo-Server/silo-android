package org.siloserver.silo.common.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals

class DiagnosticsPlaybackSessionTrackerTest {
    @Test
    fun staleRecordingCannotCrossAClosedAndReopenedIdentityGate() {
        val tracker = DiagnosticsPlaybackSessionTracker()
        tracker.open(identityKey("profile-1", 1))
        val stale = tracker.recording()

        tracker.close()
        tracker.open(identityKey("profile-2", 2))
        stale.record("old-profile-session")
        tracker.recording().record("new-profile-session")

        assertEquals(listOf("new-profile-session"), tracker.snapshot())
    }

    private fun identityKey(profileId: String, generation: Long) = DiagnosticsIdentityKey(
        binding = DiagnosticsBinding("server-1", "user-1"),
        profileId = profileId,
        ownershipGeneration = generation,
    )
}
