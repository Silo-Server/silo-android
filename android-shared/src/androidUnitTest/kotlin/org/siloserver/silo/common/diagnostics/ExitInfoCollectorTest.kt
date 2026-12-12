package org.siloserver.silo.common.diagnostics

import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.siloserver.silo.model.diagnostics.DiagnosticsAvailabilityStatus
import org.siloserver.silo.model.diagnostics.DiagnosticsCrashSource
import org.siloserver.silo.model.diagnostics.DiagnosticsDeviceSummary
import org.siloserver.silo.model.diagnostics.DiagnosticsPlatform
import org.siloserver.silo.model.diagnostics.DiagnosticsReportType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExitInfoCollectorTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun nativeCrashStoresOpaqueTombstoneWithoutPuttingItInManifest() = runTest {
        val fixture = fixture(
            records = listOf(exit(reason = AndroidExitReason.NATIVE_CRASH, trace = byteArrayOf(1, 2, 3))),
        )

        val report = fixture.collector.collect().single()

        assertContentEquals(byteArrayOf(1, 2, 3), report.directory.resolve("crash/tombstone.pb").readBytes())
        assertNull(report.manifest.crash?.stackExcerpt)
        assertEquals(DiagnosticsReportType.NATIVE_CRASH, report.manifest.report.type)
        assertEquals(DiagnosticsCrashSource.EXIT_INFO, report.manifest.crash?.source)
    }

    @Test
    fun childCrashKeepsOwnServerDestinationAfterRelaunch() = runTest {
        val fixture = fixture(
            records = listOf(exit(reason = AndroidExitReason.NATIVE_CRASH, trace = byteArrayOf(1))),
            isChild = true,
        )
        val report = fixture.collector.collect().single()
        val adult = DiagnosticsCaptureContext(
            binding = BINDING,
            profileId = "adult",
            profileEligible = true,
            noticeVersion = 2,
            status = DiagnosticsAvailabilityStatus.AVAILABLE,
            ownershipGeneration = 8,
        )
        assertEquals("profile-1", report.manifest.report.profileId)
        assertTrue(report.binding.matches(adult))
        assertFalse(report.binding.matches(adult.copy(destinationKind = DiagnosticsDestinationKind.HOSTED)))
    }

    @Test
    fun unmatchedRunTokenIsNotUploadable() = runTest {
        var traceReads = 0
        val fixture = fixture(
            records = listOf(
                exit(
                    processStateSummary = "f".repeat(32).encodeToByteArray(),
                    trace = "must not read".encodeToByteArray(),
                    onTrace = { traceReads += 1 },
                ),
            ),
        )

        assertTrue(fixture.collector.collect().isEmpty())
        assertTrue(fixture.store.list(BINDING).isEmpty())
        assertEquals(0, traceReads)
    }

    @Test
    fun exitFingerprintIsRecordedOnlyOnce() = runTest {
        val fixture = fixture(records = listOf(exit(reason = AndroidExitReason.ANR, trace = "main blocked".encodeToByteArray())))

        assertEquals(1, fixture.collector.collect().size)
        assertTrue(fixture.collector.collect().isEmpty())
        assertEquals(1, fixture.store.list(BINDING).size)
    }

    @Test
    fun anrTraceIsRedactedBeforePendingStorage() = runTest {
        val fixture = fixture(
            records = listOf(
                exit(
                    reason = AndroidExitReason.ANR,
                    trace = "Authorization: Bearer secret-token".encodeToByteArray(),
                ),
            ),
        )

        val report = fixture.collector.collect().single()
        val stack = report.directory.resolve("crash/stack.txt").readText()

        assertFalse(stack.contains("secret-token"))
        assertTrue(stack.contains("[REDACTED]"))
    }

    @Test
    fun anrIncludesPersistedBreadcrumbsFromTheExitedRun() = runTest {
        val breadcrumb = """{"ts":"2026-07-22T00:00:01Z","run":"capture-1","lvl":"I","cat":"lifecycle","tag":"AppLifecycle","msg":"foreground secret-token"}"""
        val fixture = fixture(
            records = listOf(exit(reason = AndroidExitReason.ANR, trace = "main blocked".encodeToByteArray())),
            breadcrumbs = DiagnosticsBreadcrumbSource { captureSessionId, _ ->
                if (captureSessionId == "capture-1") listOf(breadcrumb) else emptyList()
            },
        )

        val report = fixture.collector.collect().single()

        val persisted = report.directory.resolve("breadcrumbs.jsonl").readText()
        assertFalse(persisted.contains("secret-token"))
        assertTrue(persisted.contains("foreground [REDACTED]"), persisted)
        assertTrue("breadcrumbs.jsonl" in report.manifest.archive.entries)
    }

    @Test
    fun matchingJvmMarkerWinsOverDuplicateExitRecord() = runTest {
        val breadcrumb = """{"ts":"2026-07-22T00:00:01Z","run":"capture-1","lvl":"I","cat":"lifecycle","tag":"HomeScreen","msg":"home scroll state changed secret-token","attrs":{"phase":"home_scroll","outcome":"scrolling","reason":"content"}}"""
        val marker = JvmCrashMarkerRecord(
            occurredAtEpochMs = EXIT_AT,
            threadName = "main-secret-token",
            threadId = 1,
            throwableType = "java.lang.IllegalStateException-secret-token",
            stack = "java.lang.IllegalStateException: secret-token",
            binding = PendingReportBinding("server-1", "user-1", "profile-1", 7),
            captureSessionId = "capture-1",
            runToken = RUN_TOKEN,
            foreground = true,
            playbackSessionIds = listOf("playback-1"),
            deviceSnapshotJson = DEVICE_JSON,
            logLines = listOf(
                "{\"ts\":\"2026-07-22T00:00:00Z\",\"run\":\"capture-1\",\"lvl\":\"I\",\"cat\":\"crash\",\"tag\":\"Test\",\"msg\":\"Authorization: Bearer secret-token\"}",
            ),
            logDroppedCount = 0,
            logTornCount = 0,
            logGeneration = 7,
            truncated = false,
        )
        val markers = FakeMarkerSource(listOf(marker))
        val fixture = fixture(
            records = listOf(exit(reason = AndroidExitReason.JVM_CRASH, timestampMs = EXIT_AT + 100)),
            markers = markers,
            breadcrumbs = DiagnosticsBreadcrumbSource { captureSessionId, _ ->
                if (captureSessionId == "capture-1") listOf(breadcrumb) else emptyList()
            },
        )

        val reports = fixture.collector.collect()

        assertEquals(1, reports.size)
        assertEquals(DiagnosticsCrashSource.UEH, reports.single().manifest.crash?.source)
        assertFalse(reports.single().manifest.crash?.summary.orEmpty().contains("secret-token"))
        assertTrue(reports.single().manifest.crash?.summary.orEmpty().contains("illegal_state_other"))
        assertFalse(reports.single().manifest.crash?.thread.orEmpty().contains("secret-token"))
        assertFalse(reports.single().directory.resolve("crash/stack.txt").readText().contains("secret-token"))
        assertTrue(reports.single().directory.resolve("crash/stack.txt").readText().contains("[REDACTED]"))
        assertFalse(reports.single().directory.resolve("logs.jsonl").readText().contains("secret-token"))
        assertTrue(reports.single().directory.resolve("logs.jsonl").readText().contains("[REDACTED]"))
        val breadcrumbs = reports.single().directory.resolve("breadcrumbs.jsonl").readText()
        assertFalse(breadcrumbs.contains("secret-token"))
        assertTrue(breadcrumbs.contains("[REDACTED]"))
        assertTrue(breadcrumbs.contains("home scroll state changed"))
        assertTrue("breadcrumbs.jsonl" in reports.single().manifest.archive.entries)
        val crashSummary = reports.single().directory.resolve("crash/summary.json").readText()
        assertTrue(crashSummary.contains("\"exception_code\":\"illegal_state_other\""), crashSummary)
        assertFalse(crashSummary.contains("secret-token"), crashSummary)
        assertEquals(listOf(marker), markers.deleted)
        assertTrue(fixture.collector.collect().isEmpty())
        assertEquals(1, fixture.store.list(BINDING).size)
    }

    @Test
    fun jvmCrashClassificationUsesRawMessageOnlyToProduceAFixedCode() {
        val duplicate = classifyJvmFailure(
            throwableType = "java.lang.IllegalArgumentException",
            rawStack = """java.lang.IllegalArgumentException: Key \"private-title-123\" was already used. If you are using LazyColumn/Row, use a unique key.""",
        )
        val constraints = classifyJvmFailure(
            throwableType = "java.lang.IllegalArgumentException",
            rawStack = "java.lang.IllegalArgumentException: Can't represent width in Constraints",
        )
        val scroll = classifyJvmFailure(
            throwableType = "java.lang.IllegalArgumentException",
            rawStack = "java.lang.IllegalArgumentException: scroll index should be non-negative",
        )

        assertEquals(DiagnosticsJvmFailureCode.DUPLICATE_LAZY_KEY, duplicate)
        assertEquals(DiagnosticsJvmFailureCode.INVALID_LAYOUT_CONSTRAINTS, constraints)
        assertEquals(DiagnosticsJvmFailureCode.INVALID_SCROLL_POSITION, scroll)
        assertFalse(duplicate.wireValue.contains("private-title-123"))
    }

    @Test
    fun closedHostedRunRejectsStaleExitTokensAndJvmMarkersAfterRelaunch() = runTest {
        val root = temporaryFolder.newFolder()
        var summary = byteArrayOf()
        val ledger = DiagnosticsRunLedger(
            root,
            ProcessStateSummaryPublisher { summary = it },
            tokenFactory = { RUN_TOKEN },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        val publisher = DefaultDiagnosticsRuntimePublisher(
            ledger = ledger,
            logBuffer = LogRing(),
            deviceSnapshots = DeviceSnapshotCollector(DiagnosticsPlaybackSessionTrackerTest.EmptyProbe),
            deviceSnapshotCache = DeviceSnapshotCache(),
            redactionTokens = DiagnosticsRedactionTokenProvider { emptyList() },
            captureSessionIdFactory = { "capture-1" },
        )
        val binding = DiagnosticsBinding(HOSTED_DIAGNOSTICS_COLLECTOR_ID, "anonymous-hosted-device")
        publisher.publish(DiagnosticsCaptureContext(
            binding = binding,
            profileId = null,
            sourceProfileId = "adult",
            profileEligible = true,
            noticeVersion = 2,
            status = DiagnosticsAvailabilityStatus.AVAILABLE,
            ownershipGeneration = 7,
            destinationKind = DiagnosticsDestinationKind.HOSTED,
        ))
        assertEquals(RUN_TOKEN, summary.decodeToString())
        val snapshot = CrashCapture.currentSnapshotForTests()
        publisher.closeGate()
        assertTrue(summary.isEmpty())
        assertNull(CrashCapture.currentSnapshotForTests().binding)

        val restored = DiagnosticsRunLedger(root)
        val closedAt = requireNotNull(restored.find(RUN_TOKEN)?.closedAtEpochMs)
        val marker = marker(binding = requireNotNull(snapshot.binding)).copy(occurredAtEpochMs = closedAt)
        val markers = FakeMarkerSource(listOf(marker))
        var traceReads = 0
        val records = listOf(AndroidExitReason.ANR, AndroidExitReason.NATIVE_CRASH, AndroidExitReason.JVM_CRASH)
            .map { reason -> exit(reason, closedAt + 1, onTrace = { traceReads++ }) }
        val fixture = fixture(records, markers = markers, root = root, ledger = restored, now = closedAt + 1_000)
        assertTrue(fixture.collector.collect().isEmpty())
        assertEquals(0, traceReads)
        assertEquals(listOf(marker), markers.deleted)
        assertTrue(fixture.store.list(binding).isEmpty())
    }

    @Test
    fun renderedHostedJvmMarkerMatchesHostedRunAndIsCollectedThenDeleted() = runTest {
        val root = temporaryFolder.newFolder()
        val hostedBinding = DiagnosticsBinding(
            HOSTED_DIAGNOSTICS_COLLECTOR_ID,
            "anonymous-hosted-device",
        )
        val context = DiagnosticsCaptureContext(
            binding = hostedBinding,
            profileId = null,
            profileEligible = true,
            noticeVersion = 2,
            status = DiagnosticsAvailabilityStatus.AVAILABLE,
            ownershipGeneration = 7,
            destinationKind = DiagnosticsDestinationKind.HOSTED,
        )
        val ledger = DiagnosticsRunLedger(
            root,
            tokenFactory = { RUN_TOKEN },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        ledger.beginRun(context, EXIT_AT - 10_000, "hosted-capture")
        val marker = Json.decodeFromString<JvmCrashMarkerRecord>(
            CrashMarkerRenderer().render(
                thread = Thread.currentThread(),
                throwable = IllegalStateException("hosted crash"),
                runtime = CrashRuntimeSnapshot(
                    binding = PendingReportBinding(
                        serverInstanceId = hostedBinding.serverInstanceId,
                        accountUserId = hostedBinding.accountUserId,
                        profileId = null,
                        ownershipGeneration = context.ownershipGeneration,
                        destinationKind = DiagnosticsDestinationKind.HOSTED,
                    ),
                    captureSessionId = "hosted-capture",
                    runToken = RUN_TOKEN,
                    foreground = true,
                    playbackSessionIds = listOf("private-playback-session"),
                    deviceSnapshotJson = DEVICE_JSON,
                ),
                occurredAtEpochMs = EXIT_AT,
            ).decodeToString(),
        )
        assertEquals(DiagnosticsDestinationKind.HOSTED, marker.binding?.destinationKind)
        val markers = FakeMarkerSource(listOf(marker))
        val store = FilePendingReportStore(
            root,
            nowMs = { EXIT_AT + 1_000 },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        val collector = ExitInfoCollector(
            source = AndroidExitInfoSource {
                listOf(exit(reason = AndroidExitReason.JVM_CRASH, timestampMs = EXIT_AT + 100))
            },
            ledger = ledger,
            reports = store,
            markers = markers,
            environment = ExitReportEnvironment(
                appVersion = "1.0",
                appBuild = "1",
                platform = DiagnosticsPlatform.ANDROID,
                osVersion = "Android 36",
                deviceSummary = DiagnosticsDeviceSummary("Google", "Pixel", "Android 36", "phone"),
            ),
            deviceSnapshotBytes = { DEVICE_JSON.encodeToByteArray() },
            noticeVersion = { 2 },
        )

        val report = collector.collect().single()

        assertEquals(DiagnosticsDestinationKind.HOSTED, report.binding.destinationKind)
        assertEquals(hostedBinding, report.binding.binding)
        assertNull(report.binding.profileId)
        assertTrue(report.manifest.playbackSessionIds.isEmpty())
        assertFalse(report.directory.resolve("manifest.json").readText().contains("private-playback-session"))
        assertEquals(listOf(marker), markers.deleted)
        assertEquals(listOf(report.id), store.list(hostedBinding).map(PendingReport::id))
        assertTrue(collector.collect().isEmpty())
    }

    @Test
    fun recentRealMarkerMatchesLedgerPersistsReportAndIsDeletedDurably() = runTest {
        val root = temporaryFolder.newFolder()
        val ledger = DiagnosticsRunLedger(
            root,
            tokenFactory = { RUN_TOKEN },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        ledger.beginRun(
            context = DiagnosticsCaptureContext(
                binding = BINDING,
                profileId = "profile-1",
                profileEligible = true,
                noticeVersion = 2,
                status = DiagnosticsAvailabilityStatus.AVAILABLE,
                ownershipGeneration = 7,
            ),
            processStartedAtEpochMs = EXIT_AT - 10_000,
            captureSessionId = "capture-1",
        )
        FileCrashMarkerWriter(
            noBackupFilesDir = root,
            nowMs = { EXIT_AT },
            nanoTime = { 1 },
        ).write(
            Thread.currentThread(),
            IllegalStateException("recent crash"),
            CrashRuntimeSnapshot(
                binding = PendingReportBinding("server-1", "user-1", "profile-1", 7),
                captureSessionId = "capture-1",
                runToken = RUN_TOKEN,
                deviceSnapshotJson = DEVICE_JSON,
            ),
        )
        val markerDirectory = root.resolve("client-diagnostics/crash-markers")
        var directorySyncs = 0
        val markers = FileJvmCrashMarkerSource(
            noBackupFilesDir = root,
            nowMs = { EXIT_AT + 1_000 },
            fileGate = JvmCrashMarkerFileGate(),
            deleteFile = File::delete,
            syncDirectory = { directorySyncs += 1 },
            listFiles = File::listFiles,
        )
        val store = FilePendingReportStore(
            root,
            nowMs = { EXIT_AT + 1_000 },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        val collector = ExitInfoCollector(
            source = AndroidExitInfoSource { emptyList() },
            ledger = ledger,
            reports = store,
            markers = markers,
            environment = ExitReportEnvironment(
                appVersion = "1.0",
                appBuild = "1",
                platform = DiagnosticsPlatform.ANDROID,
                osVersion = "Android 36",
                deviceSummary = DiagnosticsDeviceSummary("Google", "Pixel", "Android 36", "phone"),
            ),
            deviceSnapshotBytes = { DEVICE_JSON.encodeToByteArray() },
            noticeVersion = { 2 },
        )

        val report = collector.collect().single()

        assertEquals(DiagnosticsCrashSource.UEH, report.manifest.crash?.source)
        assertTrue(markerDirectory.listFiles().orEmpty().isEmpty())
        assertEquals(1, directorySyncs)
        assertEquals(listOf(report.id), store.list(BINDING).map(PendingReport::id))
    }

    @Test
    fun terminallyUnresolvableJvmMarkersAreDeletedInsteadOfRetained() = runTest {
        val missingToken = marker(runToken = null)
        val missingLedger = marker(runToken = "f".repeat(32))
        val mismatchedBinding = marker(
            binding = PendingReportBinding("different-server", "different-user", "profile-1", 7),
        )
        val markers = FakeMarkerSource(listOf(missingToken, missingLedger, mismatchedBinding))
        val fixture = fixture(records = emptyList(), markers = markers)

        assertTrue(fixture.collector.collect().isEmpty())
        assertEquals(listOf(missingToken, missingLedger, mismatchedBinding), markers.deleted)
        assertTrue(fixture.store.list(BINDING).isEmpty())
    }

    @Test
    fun markerDeletionFailurePropagatesAfterSuccessfulReportPersistence() = runTest {
        val marker = marker()
        val markers = object : JvmCrashMarkerSource {
            override fun records() = listOf(marker)
            override fun delete(marker: JvmCrashMarkerRecord) = error("delete failed")
        }
        val fixture = fixture(records = emptyList(), markers = markers)

        assertFailsWith<IllegalStateException> { fixture.collector.collect() }
        assertEquals(1, fixture.store.list(BINDING).size)
    }

    private fun testLedger(root: File, isChild: Boolean): DiagnosticsRunLedger {
        val ledger = DiagnosticsRunLedger(
            root,
            tokenFactory = { RUN_TOKEN },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        ledger.beginRun(
            context = DiagnosticsCaptureContext(
                binding = BINDING,
                profileId = "profile-1",
                isChild = isChild,
                profileEligible = true,
                noticeVersion = 2,
                status = DiagnosticsAvailabilityStatus.AVAILABLE,
                ownershipGeneration = 7,
            ),
            processStartedAtEpochMs = EXIT_AT - 10_000,
            captureSessionId = "capture-1",
        )
        return ledger
    }

    private fun fixture(
        records: List<AndroidExitInfoRecord>,
        isChild: Boolean = false,
        markers: JvmCrashMarkerSource = FakeMarkerSource(emptyList()),
        breadcrumbs: DiagnosticsBreadcrumbSource = DiagnosticsBreadcrumbSource.None,
        root: File = temporaryFolder.newFolder(),
        ledger: DiagnosticsRunLedger = testLedger(root, isChild),
        now: Long = EXIT_AT + 1_000,
    ): Fixture {
        val store = FilePendingReportStore(
            root,
            nowMs = { now },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        val collector = ExitInfoCollector(
            source = AndroidExitInfoSource { records },
            ledger = ledger,
            reports = store,
            markers = markers,
            environment = ExitReportEnvironment(
                appVersion = "1.0",
                appBuild = "1",
                platform = DiagnosticsPlatform.ANDROID_TV,
                osVersion = "Android 36",
                deviceSummary = DiagnosticsDeviceSummary("NVIDIA", "Shield", "Android 36", "tv"),
            ),
            deviceSnapshotBytes = { DEVICE_JSON.encodeToByteArray() },
            noticeVersion = { 2 },
            redactionTokens = { listOf("secret-token") },
            breadcrumbs = breadcrumbs,
        )
        return Fixture(collector, store)
    }

    private fun exit(
        reason: Int = AndroidExitReason.JVM_CRASH,
        timestampMs: Long = EXIT_AT,
        processStateSummary: ByteArray? = RUN_TOKEN.encodeToByteArray(),
        trace: ByteArray? = null,
        onTrace: () -> Unit = {},
    ) = object : AndroidExitInfoRecord {
        override val reason = reason
        override val timestampMs = timestampMs
        override val pid = 123
        override val processName = "org.siloserver.silo"
        override val status = 0
        override val processStateSummary = processStateSummary
        override fun trace(maxBytes: Int): ByteArray? {
            onTrace()
            return trace?.copyOf(maxBytes.coerceAtMost(trace.size))
        }
    }

    private fun marker(
        runToken: String? = RUN_TOKEN,
        binding: PendingReportBinding = PendingReportBinding("server-1", "user-1", "profile-1", 7),
    ) = JvmCrashMarkerRecord(
        occurredAtEpochMs = EXIT_AT,
        threadName = "main",
        threadId = 1,
        throwableType = "java.lang.IllegalStateException",
        stack = "java.lang.IllegalStateException: crash",
        binding = binding,
        captureSessionId = "capture-1",
        runToken = runToken,
        playbackSessionIds = emptyList(),
        deviceSnapshotJson = DEVICE_JSON,
        logLines = emptyList(),
        logDroppedCount = 0,
        logTornCount = 0,
        logGeneration = 7,
        truncated = false,
    )

    private class FakeMarkerSource(private val markers: List<JvmCrashMarkerRecord>) : JvmCrashMarkerSource {
        val deleted = mutableListOf<JvmCrashMarkerRecord>()
        override fun records(): List<JvmCrashMarkerRecord> = markers.filterNot(deleted::contains)
        override fun delete(marker: JvmCrashMarkerRecord) {
            deleted += marker
        }
    }

    private data class Fixture(
        val collector: ExitInfoCollector,
        val store: FilePendingReportStore,
    )

    private companion object {
        val BINDING = DiagnosticsBinding("server-1", "user-1")
        const val RUN_TOKEN = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val EXIT_AT = 1_700_000_000_000L
        const val DEVICE_JSON = "{\"captured_at\":\"2026-07-22T00:00:00Z\"}"
    }
}
