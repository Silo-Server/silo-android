package org.siloserver.silo.common.diagnostics

import java.io.File
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrashCaptureTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun delegatesExactlyOnceWhenMarkerWriteFails() {
        var delegated = 0
        val previous = Thread.UncaughtExceptionHandler { _, _ -> delegated += 1 }
        val handler = CrashExceptionHandler(
            markerSink = CrashMarkerSink { _, _, _ -> error("disk full") },
            runtimeSnapshot = { runtime() },
            previous = previous,
        )

        handler.uncaughtException(Thread.currentThread(), IllegalStateException("boom"))

        assertEquals(1, delegated)
    }

    @Test
    fun renderedMarkerIsValidJsonAndNeverExceedsHardLimit() {
        val throwable = IllegalStateException("boom-secret-token-" + "x".repeat(100_000)).apply {
            stackTrace = Array(10_000) { index ->
                StackTraceElement("Class$index", "method$index", "File$index.kt", index)
            }
        }
        val hugeLogs = List(10_000) { index -> "{\"index\":$index,\"message\":\"${"z".repeat(2_000)}\"}" }
        val renderer = CrashMarkerRenderer()

        val bytes = renderer.render(
            thread = Thread.currentThread(),
            throwable = throwable,
            runtime = runtime(logs = hugeLogs, deviceSnapshotJson = "{\"device\":\"${"d".repeat(100_000)}\"}"),
            occurredAtEpochMs = 1_700_000_000_000,
        )

        assertTrue(bytes.size <= CrashMarkerRenderer.MAX_MARKER_BYTES)
        Json.parseToJsonElement(bytes.decodeToString())
        // Exact credential values are scrubbed cheaply; structural redaction still runs next launch.
        assertFalse(bytes.decodeToString().contains("secret-token"))
        assertTrue(bytes.decodeToString().contains("[REDACTED]"))
    }

    @Test
    fun liveRingFromANewerIdentityGenerationIsNotAttachedToTheOldRuntime() {
        val ring = LogRing()
        val runtime = runtime().copy(logBuffer = ring, logGeneration = ring.currentGeneration)
        ring.rotateGeneration()
        ring.offer("{\"msg\":\"new identity\"}")

        val bytes = CrashMarkerRenderer().render(
            thread = Thread.currentThread(),
            throwable = IllegalStateException("boom"),
            runtime = runtime,
            occurredAtEpochMs = 1_700_000_000_000,
        )
        val marker = Json.decodeFromString<JvmCrashMarkerRecord>(bytes.decodeToString())

        assertTrue(marker.logLines.isEmpty())
    }

    @Test
    fun exactRedactionProcessesLongerOverlappingValuesFirst() {
        val bytes = CrashMarkerRenderer().render(
            thread = Thread.currentThread(),
            throwable = IllegalStateException("alice-secret"),
            runtime = runtime().copy(redactionTokens = List(16) { "alice" } + "alice-secret"),
            occurredAtEpochMs = 1_700_000_000_000,
        )
        val marker = Json.decodeFromString<JvmCrashMarkerRecord>(bytes.decodeToString())

        assertTrue(marker.stack.contains("[REDACTED]"))
        assertFalse(marker.stack.contains("secret"))
    }

    @Test
    fun tooManyExactCredentialsFailClosedWithoutCrashMessagesOrLogs() {
        val credentials = List(17) { index -> "credential-$index" }
        val bytes = CrashMarkerRenderer().render(
            thread = Thread.currentThread(),
            throwable = IllegalStateException("credential-16"),
            runtime = runtime(logs = listOf("{\"msg\":\"credential-16\"}"))
                .copy(redactionTokens = credentials),
            occurredAtEpochMs = 1_700_000_000_000,
        )
        val marker = Json.decodeFromString<JvmCrashMarkerRecord>(bytes.decodeToString())

        assertEquals("", marker.threadName)
        assertEquals("java.lang.IllegalStateException", marker.stack)
        assertTrue(marker.logLines.isEmpty())
        assertFalse(bytes.decodeToString().contains("credential-16"))
    }

    @Test
    fun purgeStrictlyRemovesMatchingMalformedAndTemporaryMarkerEvidence() {
        FileCrashMarkerWriter(
            noBackupFilesDir = temporaryFolder.root,
            nowMs = { 1_700_000_000_000 },
            nanoTime = { 1 },
        ).write(Thread.currentThread(), IllegalStateException("private crash"), runtime())
        val directory = temporaryFolder.root.resolve("client-diagnostics/crash-markers")
        directory.resolve(".jvm-2-2.tmp").writeText("raw temporary private crash")
        directory.resolve("jvm-3-3.json").writeText("raw malformed private crash")
        val source = FileJvmCrashMarkerSource(
            noBackupFilesDir = temporaryFolder.root,
            fileGate = JvmCrashMarkerFileGate(),
            deleteFile = File::delete,
            syncDirectory = {},
            listFiles = File::listFiles,
        )

        source.purge(DiagnosticsBinding("server-1", "user-1"))

        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun reconciliationStrictlyPrunesExpiredFutureMalformedTemporaryAndOverCapEvidence() {
        val directory = temporaryFolder.root.resolve("client-diagnostics/crash-markers")
        assertTrue(directory.mkdirs())
        markerFile(directory, NOW - EIGHT_DAYS_MS)
        markerFile(directory, NOW + ONE_HOUR_MS)
        markerFile(directory, NOW - 10, fileTimestamp = NOW - 9)
        directory.resolve("jvm-${NOW - 8}-8.json").writeText("raw malformed private crash")
        directory.resolve("jvm-${NOW - 7}-7.json")
            .writeBytes(ByteArray(CrashMarkerRenderer.MAX_MARKER_BYTES + 1))
        directory.resolve(".jvm-${NOW - 6}-6.tmp").writeText("raw temporary private crash")
        directory.resolve("unexpected-private-evidence").writeText("raw unexpected private crash")
        assertTrue(directory.resolve("unexpected-directory").mkdir())
        val retainedTimes = listOf(NOW - 4, NOW - 3, NOW - 2, NOW - 1)
        retainedTimes.forEach { markerFile(directory, it) }
        var syncs = 0
        val source = FileJvmCrashMarkerSource(
            noBackupFilesDir = temporaryFolder.root,
            nowMs = { NOW },
            fileGate = JvmCrashMarkerFileGate(),
            deleteFile = File::delete,
            syncDirectory = { syncs += 1 },
            listFiles = File::listFiles,
        )

        val records = source.records()

        assertEquals(retainedTimes.takeLast(3), records.map(JvmCrashMarkerRecord::occurredAtEpochMs))
        assertEquals(
            retainedTimes.takeLast(3).map { "jvm-$it-1.json" },
            directory.listFiles().orEmpty().map(File::getName).sorted(),
        )
        assertEquals(1, syncs)
    }

    private fun runtime(
        logs: List<String> = listOf("{\"msg\":\"safe\"}"),
        deviceSnapshotJson: String? = "{\"captured_at\":\"2026-07-22T00:00:00Z\"}",
    ) = CrashRuntimeSnapshot(
        binding = PendingReportBinding("server-1", "user-1", "profile-1", 7),
        captureSessionId = "capture-1",
        runToken = "a".repeat(32),
        foreground = true,
        playbackSessionIds = listOf("playback-1"),
        deviceSnapshotJson = deviceSnapshotJson,
        logLines = logs,
        logDroppedCount = 2,
        logTornCount = 1,
        logGeneration = 7,
        redactionTokens = listOf("secret-token"),
    )

    private fun markerFile(
        directory: File,
        occurredAtEpochMs: Long,
        fileTimestamp: Long = occurredAtEpochMs,
    ): File = directory.resolve("jvm-$fileTimestamp-1.json").also { file ->
        file.writeBytes(
            CrashMarkerRenderer().render(
                thread = Thread.currentThread(),
                throwable = IllegalStateException("private crash"),
                runtime = runtime(),
                occurredAtEpochMs = occurredAtEpochMs,
            ),
        )
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val ONE_HOUR_MS = 60L * 60 * 1_000
        const val EIGHT_DAYS_MS = 8L * 24 * 60 * 60 * 1_000
    }
}
