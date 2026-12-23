package org.siloserver.silo.common.diagnostics

import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.siloserver.silo.model.diagnostics.DiagnosticsAvailabilityStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsRunLedgerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun publishesOnlyOpaqueTokenAndPersistsIdentityMappingLocally() = runTest {
        val published = mutableListOf<ByteArray>()
        val root = temporaryFolder.newFolder("ledger")
        val ledger = DiagnosticsRunLedger(
            root,
            ProcessStateSummaryPublisher { published += it },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        val context = context("server-secret", "user-secret", "profile-secret", generation = 4)

        val token = ledger.beginRun(context, processStartedAtEpochMs = 100, captureSessionId = "capture-secret")

        assertEquals(listOf(token), published.map { it.decodeToString() })
        val summary = published.single().decodeToString()
        listOf("server-secret", "user-secret", "profile-secret", "capture-secret").forEach {
            assertFalse(summary.contains(it), summary)
        }
        assertTrue(token.matches(Regex("[0-9a-f]{32}")), token)

        val restored = DiagnosticsRunLedger(
            root,
            directorySync = {},
            atomicRename = ::testAtomicRename,
        ).find(token)
        assertEquals(context.binding, restored?.binding)
        assertEquals("profile-secret", restored?.profileId)
        assertEquals("capture-secret", restored?.captureSessionId)
        assertEquals(4, restored?.ownershipGeneration)
    }

    @Test
    fun closedRunKeepsItsOriginalCutoffWhenAndroidRejectsSummaryUpdates() = runTest {
        val root = temporaryFolder.newFolder()
        val ledger = DiagnosticsRunLedger(
            root,
            ProcessStateSummaryPublisher { check(it.isNotEmpty()) },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        val token = ledger.beginRun(context("s", "u", "adult", 1), 100, "capture")
        ledger.closeRun(token, 200)
        ledger.closeRun(token, 300)

        val run = requireNotNull(DiagnosticsRunLedger(root).find(token))
        assertTrue(run.accepts(199))
        assertFalse(run.accepts(200))
        assertFalse(run.accepts(201))
    }

    private fun context(
        server: String,
        user: String,
        profile: String?,
        generation: Long,
    ) = DiagnosticsCaptureContext(
        binding = DiagnosticsBinding(server, user),
        profileId = profile,
        profileEligible = true,
        noticeVersion = 1,
        status = DiagnosticsAvailabilityStatus.AVAILABLE,
        ownershipGeneration = generation,
    )
}
