package org.siloserver.silo.common.downloads

import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadReclaimPlannerTest {
    @Test
    fun reclaimExcludesIncompleteFailedAndUnwatchedRows() {
        val plan = DownloadReclaimPlanner().plan(
            rows = listOf(
                row(id = "watched", status = "completed", bytes = 100, completed = true),
                row(id = "unwatched", status = "completed", bytes = 200, completed = false),
                row(id = "downloading", status = "downloading", bytes = 300, completed = true),
                row(id = "failed", status = "failed", bytes = 400, completed = true),
                row(id = "playing", status = "completed", bytes = 500, completed = true, inUse = true),
            ),
        )

        assertEquals(listOf("watched"), plan.items.map { it.recordId })
        assertEquals(100L, plan.totalBytes)
        assertEquals(1, plan.count)
    }

    private fun row(
        id: String,
        inUse: Boolean = false,
        status: String,
        bytes: Long,
        completed: Boolean,
    ) = DownloadReclaimCandidate(
        recordId = id,
        inUse = inUse,
        contentId = "content-$id",
        mediaFileId = id.hashCode(),
        title = id,
        status = status,
        fileSizeBytes = bytes,
        completed = completed,
        updatedAtMs = 1,
    )
}
