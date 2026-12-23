package org.siloserver.silo.common.data.repository

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.common.data.db.entity.UserItemStateEntity

class LatestProgressTest {

    private fun row(fileId: Int, position: Double, updatedAtMs: Long) = UserItemStateEntity(
        serverId = "s1",
        accountId = "a1",
        profileId = "p1",
        contentId = "c1",
        fileId = fileId,
        positionSeconds = position,
        durationSeconds = 7200.0,
        audioFingerprint = null,
        subtitleFingerprint = null,
        cfi = null,
        readProgress = null,
        clientUpdatedAtMs = updatedAtMs,
        serverUpdatedAtMs = null,
    )

    @Test
    fun newestWriteWinsAcrossFileVersions() {
        val progress = listOf(
            row(fileId = 1, position = 2400.0, updatedAtMs = 1_000),
            row(fileId = 2, position = 300.0, updatedAtMs = 5_000),
        ).latestProgress()

        assertEquals(2, progress?.fileId)
        assertEquals(300.0, progress?.positionSeconds)
    }
}
