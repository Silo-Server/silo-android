package org.siloserver.silo.model.navigation

import org.siloserver.silo.model.personal.UserLibrary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A server library of type "mixed" holds movies and series in one folder.
 * Leaving it out of the video types did not degrade it — it erased it: the type
 * mapped to no [MediaMode], so the library never reached navigation, search or
 * browse on either platform and nothing indicated anything was missing.
 * silo-apple hit the same thing (#93).
 */
class MixedLibraryModeTest {

    @Test
    fun `a mixed library is a video library on both platforms`() {
        val mixed = UserLibrary(1, "Media", "mixed")
        assertEquals(setOf(MediaMode.Video), mixed.mobileMediaModes())
        assertEquals(setOf(MediaMode.Video), mixed.tvMediaModes())
    }
}

/** `books` says nothing about what the library holds: `book_formats` does. */
class BooksLibraryModeTest {
    private fun books(vararg formats: String) = UserLibrary(1, "Books", "books", bookFormats = formats.toList())

    @Test
    fun `a books library shows for each format it holds`() {
        assertEquals(setOf(MediaMode.Audio, MediaMode.Reading), books("audiobook", "ebook").mobileMediaModes())
        assertEquals(setOf(MediaMode.Audio), books("audiobook").mobileMediaModes())
        assertEquals(setOf(MediaMode.Reading), books("ebook").mobileMediaModes())
    }

    @Test
    fun `TV keeps a books library with audiobooks and leaves out one with ebooks only`() {
        assertEquals(setOf(MediaMode.Audio), books("audiobook", "ebook").tvMediaModes())
        assertEquals(emptySet(), books("ebook").tvMediaModes())
    }

    @Test
    fun `hiding audiobooks hides only a library that holds nothing else`() {
        assertTrue(books("audiobook").holdsOnlyAudiobooks)
        assertFalse(books("audiobook", "ebook").holdsOnlyAudiobooks)
        assertFalse(books("ebook").holdsOnlyAudiobooks)
    }

    /** No answer, or a format this app does not know, must not make the library disappear. */
    @Test
    fun `a books library without a known format counts as holding both`() {
        assertEquals(setOf(MediaMode.Audio, MediaMode.Reading), books().mobileMediaModes())
        assertEquals(setOf(MediaMode.Audio, MediaMode.Reading), books("scroll").mobileMediaModes())
    }
}
