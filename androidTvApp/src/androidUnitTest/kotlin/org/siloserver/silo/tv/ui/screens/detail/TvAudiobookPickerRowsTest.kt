package org.siloserver.silo.tv.ui.screens.detail

import org.siloserver.silo.model.catalog.FileVersion
import kotlin.test.Test
import kotlin.test.assertEquals

class TvAudiobookPickerRowsTest {

    /** 0:00–1:00, a gap, 2:00–3:00, then 3:00 to the end at 5:00. */
    private val chapters = listOf(
        TvAudiobookPickerEntry("One", 0.0, endSeconds = 60.0),
        TvAudiobookPickerEntry("Two", 120.0, endSeconds = 180.0),
        TvAudiobookPickerEntry("Three", 180.0),
    )

    private fun rows(position: Double?, isWatched: Boolean = false) = pickerRows(chapters, 300.0, position, isWatched)

    @Test
    fun `the chapter being heard shows its progress and the ones before it are done`() {
        assertEquals(listOf(60.0, 60.0, 120.0), rows(150.0).map { it.durationSeconds })
        assertEquals(listOf(true, false, false), rows(150.0).map { it.isDone })
        assertEquals(listOf(null, 0.5f, null), rows(150.0).map { it.progress })
    }

    @Test
    fun `in a gap the finished chapter is not the current one`() {
        assertEquals(listOf(true, false, false), rows(90.0).map { it.isDone })
        assertEquals(listOf(null, null, null), rows(90.0).map { it.progress })
    }

    @Test
    fun `a book left in its last seconds is finished`() {
        assertEquals(listOf(true, true, false), rows(294.0).map { it.isDone })
        assertEquals(listOf(true, true, true), rows(296.0).map { it.isDone })
    }

    @Test
    fun `a second listen of a finished book counts from its own place`() {
        assertEquals(listOf(true, true, true), rows(position = null, isWatched = true).map { it.isDone })
        assertEquals(listOf(true, false, false), rows(150.0, isWatched = true).map { it.isDone })
    }

    @Test
    fun `parts without a number of their own count from one`() {
        assertEquals(listOf(1, 2, 3), List(3) { audiobookPartNumber(FileVersion(it), it) })
        assertEquals(2, audiobookPartNumber(FileVersion(7, presentationPartIndex = 2), 0))
    }
}
