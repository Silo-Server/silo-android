package org.siloserver.silo.common.ui

import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.LeafItemUserData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DetailResumeTest {
    @Test
    fun savedPointFollowsTheEditionAcrossVersions() {
        val original = FileVersion(fileId = 1)
        val otherResolution = FileVersion(fileId = 2)
        val extended = FileVersion(fileId = 3, editionKey = "extended")
        val versions = listOf(original, otherResolution, extended)
        val saved = LeafItemUserData(positionSeconds = 600.0, durationSeconds = 1200.0, lastFileId = 1)
        val position = detailResumePosition(saved, otherResolution, versions)
        assertEquals(0.5f, resumeFraction(position, saved.durationSeconds))
        assertNull(detailResumePosition(saved, extended, versions))

        // A file from another library can still identify its cut by key.
        val elsewhere = saved.copy(lastFileId = 4, lastEditionKey = "extended")
        assertEquals(600.0, detailResumePosition(elsewhere, extended, versions))
        assertNull(detailResumePosition(elsewhere, original, versions))
    }

    @Test
    fun progressFollowsTheSamePartAcrossEncodes() {
        val first = FileVersion(fileId = 1, presentationGroupKey = "cut", presentationPartIndex = 1, presentationPartTotal = 2)
        val second = first.copy(fileId = 2, presentationPartIndex = 2)
        val alternate = second.copy(fileId = 3)
        val other = second.copy(fileId = 4, presentationGroupKey = "other")
        val versions = listOf(first, second, alternate, other)
        val saved = LeafItemUserData(positionSeconds = 600.0, lastFileId = 2)
        assertNull(detailResumePosition(saved, first, versions))
        assertNull(detailResumePosition(saved, other, versions))
        assertEquals(600.0, detailResumePosition(saved, alternate, versions))
    }

    @Test
    fun resumeNeedsAUsablePositionAndFillAlsoNeedsAKnownDuration() {
        assertNull(eligibleResumePosition(30.0, 600.0))
        assertNull(eligibleResumePosition(595.0, 600.0))
        assertNull(eligibleResumePosition(Double.NaN, 600.0))
        for (unknown in listOf(null, 0.0, Double.POSITIVE_INFINITY, Double.NaN)) {
            val position = eligibleResumePosition(300.0, unknown)
            assertEquals(300.0, position)
            assertNull(resumeFraction(position, unknown))
        }
    }
}
