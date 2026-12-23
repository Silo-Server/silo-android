package org.siloserver.silo.android.ui.screens.downloads

import org.siloserver.silo.model.download.DownloadStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadStatusLabelTest {
    @Test
    fun localCompletionIsReadyDespiteServerAdmissionStatus() {
        for (server in listOf(DownloadStatus.Ready, DownloadStatus.Queued)) {
            val status = downloadItemDisplayStatus(DownloadStatus.Completed, server)
            val state = downloadItemFileState(status, hasLocalMedia = true)
            assertEquals(true, state.isComplete)
            assertEquals(1f, downloadItemDisplayProgress(status, rawProgress = 0f, hasLocalMedia = true))
        }
    }

    @Test
    fun serverReadyCannotHideMissingCompletedLocalFile() {
        val status = downloadItemDisplayStatus(DownloadStatus.Completed, DownloadStatus.Ready)
        val state = downloadItemFileState(status, hasLocalMedia = false)
        assertEquals(false, state.isComplete)
        assertEquals(true, state.isMissingLocal)
    }
}
