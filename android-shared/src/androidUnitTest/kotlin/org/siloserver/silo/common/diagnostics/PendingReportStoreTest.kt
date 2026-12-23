package org.siloserver.silo.common.diagnostics

import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.siloserver.silo.model.diagnostics.DiagnosticsArchive
import org.siloserver.silo.model.diagnostics.DiagnosticsConsent
import org.siloserver.silo.model.diagnostics.DiagnosticsConsentMode
import org.siloserver.silo.model.diagnostics.DiagnosticsDestination
import org.siloserver.silo.model.diagnostics.DiagnosticsDeviceSummary
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.diagnostics.DiagnosticsLogSummary
import org.siloserver.silo.model.diagnostics.DiagnosticsManifest
import org.siloserver.silo.model.diagnostics.DiagnosticsPlatform
import org.siloserver.silo.model.diagnostics.DiagnosticsReport
import org.siloserver.silo.model.diagnostics.DiagnosticsReportType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingReportStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val binding = PendingReportBinding("server-1", "user-1", "adult-1", 7)

    @Test
    fun savePublishesCompleteReportAndLoadRoundTrips() {
        val store = newStore(nowMs = { day(10) })

        val saved = store.save(capture(day = 10, fingerprint = "fp-1"))

        assertTrue(saved.directory.isDirectory)
        assertEquals(
            setOf("binding.json", "manifest.json", "state.json", "device.json", "logs.jsonl"),
            saved.directory.listFiles().orEmpty().mapTo(mutableSetOf(), File::getName),
        )
        val bindingText = saved.directory.resolve("binding.json").readText()
        assertFalse(bindingText.contains("token", ignoreCase = true), bindingText)
        assertFalse(bindingText.contains("https://"), bindingText)
        assertEquals(saved, store.load(saved.id))
        assertEquals(listOf(saved.id), store.list(binding.binding).map(PendingReport::id))
        assertTrue(store.hasSeenFingerprint("fp-1"))
    }

    @Test
    fun expiryPrunesReportsFingerprintsAndThrottleEntries() {
        var now = day(1)
        val store = newStore(nowMs = { now }, retentionMs = day(7))
        val old = store.save(capture(day = 1, fingerprint = "old"))
        store.markThrottled("crash:old", atEpochMs = day(1))
        assertTrue(store.isThrottled("crash:old", windowMs = day(7)))

        now = day(9) + 1

        assertTrue(store.list(binding.binding).isEmpty())
        assertNull(store.load(old.id))
        assertFalse(store.hasSeenFingerprint("old"))
        assertFalse(store.isThrottled("crash:old", windowMs = day(7)))
    }

    @Test
    fun stateDeleteAndBindingPurgeArePersistentAndScoped() {
        val store = newStore(nowMs = { day(10) })
        val first = store.save(capture(day = 9, fingerprint = "first"))
        val otherBinding = PendingReportBinding("server-2", "user-1", null, 8)
        val other = store.save(capture(day = 10, fingerprint = "other", binding = otherBinding))

        store.markState(first.id, PendingReportStatus.RETRYABLE, errorCode = "busy")
        val updated = assertNotNull(store.load(first.id))
        assertEquals(PendingReportStatus.RETRYABLE, updated.state.status)
        assertEquals("busy", updated.state.errorCode)
        assertEquals(1, updated.state.attemptCount)

        store.purge(binding.binding)
        assertNull(store.load(first.id))
        assertNotNull(store.load(other.id))
        store.delete(other.id)
        assertNull(store.load(other.id))
    }

    @Test
    fun interruptedHostedEnvelopeStagingIsDiscardedAndTreatedAsMissing() {
        val store = newStore(nowMs = { day(10) })
        val hostedBinding = hostedBinding()
        val report = store.save(capture(day = 10, fingerprint = "hosted", binding = hostedBinding))
        val staging = report.directory.resolve(".hosted-envelope-staging-${"a".repeat(32)}")
        assertTrue(staging.mkdirs())
        staging.resolve("manifest.json").writeText("partial")

        assertEquals(HostedEnvelopeLoadResult.Missing, store.loadHostedEnvelope(report.id))
        assertFalse(staging.exists(), "an uncommitted generation must never become the retry envelope")
        assertNull(store.load(report.id)?.state?.hostedEnvelopeGeneration)
    }

    @Test
    fun hostedDeletionIntentIsDurableForEnvelopeOrRemoteIdentity() {
        val store = newStore(nowMs = { day(10) })
        val hostedBinding = hostedBinding()
        val envelopeReport = store.save(capture(day = 8, fingerprint = "hosted-envelope", binding = hostedBinding))
        val bundle = FileDiagnosticsBundleBuilder().build(envelopeReport, redactionTokens = emptyList())
        store.saveHostedEnvelope(envelopeReport.id, bundle)
        val interruptedCopy = temporaryFolder.newFolder("hosted-delete-interrupted")
        envelopeReport.directory.copyRecursively(interruptedCopy, overwrite = true)
        val remoteReport = store.save(capture(day = 9, fingerprint = "hosted-remote", binding = hostedBinding))
        store.markHostedProcessing(remoteReport.id, "ABC123")
        val localOnly = store.save(capture(day = 10, fingerprint = "hosted-local", binding = hostedBinding))

        store.stageHostedDeletionAndDelete(envelopeReport.id)
        store.stageHostedDeletionAndDelete(remoteReport.id)
        store.stageHostedDeletionAndDelete(localOnly.id)

        assertNull(store.load(envelopeReport.id))
        assertNull(store.load(remoteReport.id))
        assertNull(store.load(localOnly.id))
        assertEquals(
            listOf(envelopeReport.id, remoteReport.id, localOnly.id).sorted(),
            store.hostedDeletionIntents(),
        )

        // Simulate a process stopping after the atomic intent write but before
        // local evidence removal by restoring the report bytes while leaving
        // the durable UUID intent in place.
        interruptedCopy.copyRecursively(envelopeReport.directory, overwrite = true)
        assertTrue(envelopeReport.directory.isDirectory)

        val restarted = newStore(nowMs = { day(11) })
        assertFalse(envelopeReport.directory.exists())
        assertEquals(
            listOf(envelopeReport.id, remoteReport.id, localOnly.id).sorted(),
            restarted.hostedDeletionIntents(),
        )
        restarted.completeHostedDeletion(envelopeReport.id)
        assertEquals(listOf(localOnly.id, remoteReport.id).sorted(), restarted.hostedDeletionIntents())
        restarted.completeHostedDeletion(remoteReport.id)
        restarted.completeHostedDeletion(localOnly.id)
        assertTrue(restarted.hostedDeletionIntents().isEmpty())
    }

    @Test
    fun startupStrictlyRemovesStagingAndMalformedUuidEvidence() {
        val root = temporaryFolder.root.resolve("store/client-diagnostics/pending")
        assertTrue(root.mkdirs())
        val staging = root.resolve(".staging-${"a".repeat(32)}")
        assertTrue(staging.mkdirs())
        staging.resolve("logs.jsonl").writeText("raw staging evidence")
        val malformed = root.resolve("b".repeat(32))
        assertTrue(malformed.mkdirs())
        malformed.resolve("logs.jsonl").writeText("raw malformed evidence")

        newStore(nowMs = { day(10) })

        assertFalse(staging.exists())
        assertFalse(malformed.exists())
    }

    @Test
    fun startupCleanupFailureIsContainedButEveryLaterBoundaryRetriesStrictly() {
        val root = temporaryFolder.root.resolve("store/client-diagnostics/pending")
        assertTrue(root.mkdirs())
        val staging = root.resolve(".staging-${"e".repeat(32)}")
        assertTrue(staging.mkdirs())
        staging.resolve("logs.jsonl").writeText("raw startup evidence")
        var failDeletion = true

        val store = newStore(
            nowMs = { day(10) },
            deleteRecursively = { file ->
                if (failDeletion && file == staging) false else file.deleteRecursively()
            },
        )

        assertTrue(staging.exists(), "construction must remain available so the identity gate can install")
        assertFailsWith<IllegalStateException> { store.list(binding.binding) }
        assertFailsWith<IllegalStateException> { store.purge(binding.binding) }

        failDeletion = false
        store.purge(binding.binding)
        assertFalse(staging.exists())
    }

    @Test
    fun hostedQuotaEvictionRetainsHandoffAuthorityUntilTurnOffStagesErasure() {
        val hostedBinding = hostedBinding()
        val store = newStore(nowMs = { day(10) }, maxReportsPerBinding = 1, retentionMs = day(30))
        val evicted = store.save(capture(day = 9, fingerprint = "hosted-evicted", binding = hostedBinding))
        store.markHostedProcessing(evicted.id, "ABC123")

        val retained = store.save(capture(day = 10, fingerprint = "hosted-retained", binding = hostedBinding))

        assertNull(store.load(evicted.id))
        assertNotNull(store.load(retained.id))
        assertEquals(hostedBinding.binding, store.hostedReadyBinding(evicted.id))
        assertTrue(store.hostedReadyReports().isEmpty())
        assertTrue(store.hostedDeletionIntents().isEmpty())

        store.purge(hostedBinding.binding)
        assertEquals(listOf(evicted.id, retained.id).sorted(), store.hostedDeletionIntents())
    }

    @Test
    fun hostedReadyReceiptSurvivesEvidenceDeletionAndRestartUntilErasureCompletes() {
        val hostedBinding = hostedBinding()
        val store = newStore(nowMs = { day(10) })
        val report = store.save(capture(day = 10, fingerprint = "hosted-ready", binding = hostedBinding))
        store.markHostedProcessing(report.id, "ABC123")
        val interruptedCopy = temporaryFolder.newFolder("hosted-ready-interrupted")
        report.directory.copyRecursively(interruptedCopy, overwrite = true)

        store.recordHostedReadyAndDelete(report.id, hostedBinding, "ABC123")

        assertNull(store.load(report.id))
        assertFalse(report.directory.exists())
        assertEquals(hostedBinding.binding, store.hostedReadyBinding(report.id))
        assertTrue(store.hostedDeletionIntents().isEmpty())

        // Simulate stopping after the atomic UUID receipt write but before raw
        // evidence removal. Startup must hide and finish removing the evidence.
        interruptedCopy.copyRecursively(report.directory, overwrite = true)
        assertTrue(report.directory.isDirectory)
        val restarted = newStore(nowMs = { day(11) })
        assertFalse(report.directory.exists())
        assertNull(restarted.load(report.id))
        assertEquals(hostedBinding.binding, restarted.hostedReadyBinding(report.id))
        assertEquals("ABC123", restarted.hostedReadyReports().single().shortId)

        restarted.stageHostedDeletionAndDelete(report.id)
        assertEquals(listOf(report.id), restarted.hostedDeletionIntents())
        assertEquals(hostedBinding.binding, restarted.hostedReadyBinding(report.id))
        assertTrue(restarted.hostedReadyReports().isEmpty())
        restarted.completeHostedDeletion(report.id)
        assertTrue(restarted.hostedDeletionIntents().isEmpty())
        assertNull(restarted.hostedReadyBinding(report.id))
    }

    private fun newStore(
        nowMs: () -> Long,
        maxReportsPerBinding: Int = 3,
        retentionMs: Long = day(7),
        deleteRecursively: (File) -> Boolean = File::deleteRecursively,
    ): FilePendingReportStore = FilePendingReportStore(
        noBackupFilesDir = temporaryFolder.root.resolve("store"),
        nowMs = nowMs,
        maxReportsPerBinding = maxReportsPerBinding,
        retentionMs = retentionMs,
        deleteRecursively = deleteRecursively,
        directorySync = {},
        atomicRename = ::testAtomicRename,
    )

    private fun hostedBinding() = PendingReportBinding(
        serverInstanceId = HOSTED_DIAGNOSTICS_COLLECTOR_ID,
        accountUserId = "anonymous-hosted-device",
        profileId = null,
        ownershipGeneration = 7,
        destinationKind = DiagnosticsDestinationKind.HOSTED,
    )

    private fun capture(
        day: Int,
        fingerprint: String,
        binding: PendingReportBinding = this.binding,
    ) = PendingReportCapture(
        binding = binding,
        manifest = manifest(day, binding),
        artifacts = mapOf(
            "device.json" to "{\"captured_at\":\"2026-07-22T00:00:00Z\"}".encodeToByteArray(),
            "logs.jsonl" to "{\"msg\":\"safe\"}\n".encodeToByteArray(),
        ),
        fingerprint = fingerprint,
        capturedAtEpochMs = day(day),
    )

    private fun manifest(day: Int, binding: PendingReportBinding) = DiagnosticsManifest(
        schemaVersion = 1,
        report = DiagnosticsReport(
            type = DiagnosticsReportType.MANUAL,
            capturedAt = "2026-07-${day.toString().padStart(2, '0')}T00:00:00Z",
            captureSessionId = "capture-$day",
            appVersion = "1.0",
            appBuild = "1",
            platform = DiagnosticsPlatform.ANDROID,
            osVersion = "36",
            profileId = binding.profileId,
        ),
        destination = DiagnosticsDestination(binding.serverInstanceId),
        consent = DiagnosticsConsent(DiagnosticsConsentMode.MANUAL, 1),
        deviceSummary = DiagnosticsDeviceSummary("Google", "Shield", "Android 36", "tv"),
        playbackSessionIds = emptyList(),
        logSummary = DiagnosticsLogSummary(1, 0, 0, listOf(DiagnosticsLogCategory.OTHER), false),
        archive = DiagnosticsArchive(listOf("manifest.json"), 0, 0, "0".repeat(64)),
    )

    private companion object {
        fun day(value: Int): Long = value * 24L * 60 * 60 * 1_000
    }
}
