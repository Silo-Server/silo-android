package org.siloserver.silo.common.diagnostics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsFileLoggerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun rotatesAppendOnlySegmentsAndKeepsOnlyTheNewestBoundedSet() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val logger = DiagnosticsFileLogger(
            noBackupFilesDir = temporaryFolder.newFolder("segments"),
            writerDispatcher = dispatcher,
            channelCapacity = 16,
            maxSegments = 2,
            maxSegmentBytes = 14,
            directorySync = {},
        )

        logger.start(generation = 9)
        repeat(5) { logger.offer("line-$it") }
        advanceUntilIdle()
        val frozen = logger.freeze(expectedGeneration = 9)

        assertEquals(2, frozen.files.size)
        assertEquals(listOf("line-2", "line-3", "line-4"), frozen.files.flatMap { it.readLines() })
        assertTrue(frozen.files.all { it.length() <= 14 })
        assertEquals(frozen.files.sumOf { it.length() }, frozen.bytes)
    }

    @Test
    fun startupReconcilesCrashInterruptedFrozenGeneration() = runTest {
        val noBackup = temporaryFolder.newFolder("restart-frozen")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = DiagnosticsFileLogger(noBackup, writerDispatcher = dispatcher, directorySync = {})
        first.start(generation = 17)
        first.offer("raw captured line")
        advanceUntilIdle()
        val frozen = first.freeze(expectedGeneration = 17)
        val generationDirectory = noBackup.resolve("client-diagnostics/logs/generation-17")
        assertTrue(generationDirectory.isDirectory)
        assertTrue(frozen.files.isNotEmpty())

        // Simulates process death after the pending report publish and before raw cleanup.
        DiagnosticsFileLogger(noBackup, writerDispatcher = dispatcher, directorySync = {})

        assertFalse(generationDirectory.exists())
    }
}
