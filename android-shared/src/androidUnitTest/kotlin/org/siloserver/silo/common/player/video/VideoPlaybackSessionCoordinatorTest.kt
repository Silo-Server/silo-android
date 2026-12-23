package org.siloserver.silo.common.player.video

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.diagnostics.SiloLog
import kotlin.test.AfterTest

class VideoPlaybackSessionCoordinatorTest {
    @AfterTest
    fun tearDown() {
        SiloLog.installSink(null)
    }

    @Test
    fun startLogsOnlyTypedFailureCodeAndNeverHumanFacingMessage() = runTest {
        val lines = mutableListOf<String>()
        SiloLog.installSink { lines += it }
        val starter = object : VideoPlaybackStarter {
            override suspend fun start(request: VideoPlaybackStartRequest): VideoPlaybackStartResult =
                VideoPlaybackStartResult.Error(
                    contentId = "private-content-id",
                    message = "Private Movie cannot be played from secret.example",
                    diagnosticsCode = PlaybackDiagnosticsCode.serverTerminal("no_alternate_version"),
                )
        }

        VideoPlaybackSessionCoordinator(starter).start(
            VideoPlaybackStartRequest(
                contentId = "movie-123",
                preferredFileId = 44,
                roomId = null,
                resumePositionOverride = 1887.25,
            ),
        )

        val failure = lines.single { it.contains("video start failed") }
        assertTrue(failure.contains("no_alternate_version"), failure)
        assertFalse(failure.contains("Private Movie"), failure)
        assertFalse(failure.contains("secret.example"), failure)
        assertFalse(failure.contains("private-content-id"), failure)
    }
}
