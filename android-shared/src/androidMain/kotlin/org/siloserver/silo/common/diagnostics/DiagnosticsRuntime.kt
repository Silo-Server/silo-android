package org.siloserver.silo.common.diagnostics

import java.util.UUID

class DefaultDiagnosticsRuntimePublisher(
    private val ledger: DiagnosticsRunLedger,
    private val logBuffer: DiagnosticsLogBuffer,
    private val deviceSnapshots: DeviceSnapshotCollector,
    private val deviceSnapshotCache: DeviceSnapshotCache,
    private val redactionTokens: DiagnosticsRedactionTokenProvider,
    private val playbackSessions: DiagnosticsPlaybackSessionTracker = DiagnosticsPlaybackSessionTracker(),
    private val processStartedAtEpochMs: Long = System.currentTimeMillis(),
    private val captureSessionIdFactory: () -> String = { UUID.randomUUID().toString() },
) : DiagnosticsRuntimePublisher {
    private var active: PublishedRuntime? = null

    @Synchronized
    override fun closeGate() {
        playbackSessions.close()
        CrashCapture.closeGate()
        val run = active ?: return
        // A failed write leaves this run pending. A retry must not move the
        // cutoff past a crash that happened after the profile changed.
        val cutoff = run.closingAt ?: System.currentTimeMillis()
        run.closingAt = cutoff
        ledger.closeRun(run.runToken, cutoff)
        active = null
    }

    override suspend fun publish(context: DiagnosticsCaptureContext) {
        require(context.profileEligible)
        CrashCapture.installLogBuffer(logBuffer)
        val (playbackScope, published) = synchronized(this) {
            active?.let { run ->
                if (run.closingAt != null || run.identityKey != context.identityKey) closeGate()
            }
            val runtime = active ?: run {
                val captureSessionId = captureSessionIdFactory().take(128)
                val runToken = ledger.beginRun(context, processStartedAtEpochMs, captureSessionId)
                PublishedRuntime(context.identityKey, captureSessionId, runToken).also { active = it }
            }
            playbackSessions.open(context.identityKey) to runtime
        }
        val snapshot = runCatching {
            deviceSnapshots.capture(org.siloserver.silo.model.diagnostics.DiagnosticsDeviceProvenance.PRE_FAILURE)
        }.getOrNull()
        if (snapshot != null) deviceSnapshotCache.update(snapshot)
        val logs = logBuffer.snapshot()
        val tokens = runCatching { redactionTokens.tokens(context.destinationKind) }.getOrDefault(emptyList())
        playbackSessions.commitIfCurrent(playbackScope) { playbackSessionIds ->
            CrashCapture.updateSnapshot(CrashRuntimeSnapshot(
                identityKey = context.identityKey,
                binding = PendingReportBinding(
                    serverInstanceId = context.binding.serverInstanceId,
                    accountUserId = context.binding.accountUserId,
                    profileId = context.profileId,
                    ownershipGeneration = context.ownershipGeneration,
                    destinationKind = context.destinationKind,
                ),
                captureSessionId = published.captureSessionId,
                runToken = published.runToken,
                playbackSessionIds = if (context.destinationKind == DiagnosticsDestinationKind.HOSTED) {
                    emptyList()
                } else {
                    playbackSessionIds
                },
                deviceSnapshotJson = deviceSnapshotCache.currentBytes()?.decodeToString(),
                logLines = logs.lines,
                logDroppedCount = logs.droppedCount,
                logTornCount = logs.tornCount,
                logGeneration = logs.generation,
                redactionTokens = tokens,
            ))
        }
    }

    private data class PublishedRuntime(
        val identityKey: DiagnosticsIdentityKey,
        val captureSessionId: String,
        val runToken: String,
        var closingAt: Long? = null,
    )
}
