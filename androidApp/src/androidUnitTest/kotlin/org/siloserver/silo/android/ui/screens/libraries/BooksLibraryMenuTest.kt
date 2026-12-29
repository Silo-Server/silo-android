package org.siloserver.silo.android.ui.screens.libraries

import org.siloserver.silo.model.personal.UserLibrary
import kotlin.test.Test
import kotlin.test.assertEquals

/** A books library names no format in its type, so the menu and the switch must read what it holds. */
class BooksLibraryMenuTest {
    private var id = 0
    private fun library(type: String, vararg formats: String) = UserLibrary(++id, "Library $id", type, bookFormats = formats.toList())

    @Test
    fun `every books library is in the menu, under what it is for`() {
        val both = library("books", "audiobook", "ebook")
        val audiobooks = library("books", "audiobook")
        val ebooks = library("books", "ebook")
        val movies = library("movies")
        val manga = library("manga")
        assertEquals(
            listOf(
                LibraryMenuGroup.Watch to listOf(movies),
                LibraryMenuGroup.Listen to listOf(audiobooks),
                LibraryMenuGroup.Books to listOf(both),
                LibraryMenuGroup.Read to listOf(ebooks, manga),
            ),
            LibraryMenuGroup.grouped(listOf(both, audiobooks, ebooks, movies, manga)),
        )
    }

    @Test
    fun `only a library with both formats can be narrowed, and hiding audiobooks takes their side away`() {
        val both = library("books", "audiobook", "ebook")
        assertEquals(listOf(null, "audiobook", "ebook"), both.mediaScopes(showAudiobooks = true))
        assertEquals(listOf(null, "ebook"), both.mediaScopes(showAudiobooks = false))
        assertEquals(listOf<String?>(null), library("books", "ebook").mediaScopes(showAudiobooks = true))
        assertEquals(listOf<String?>("movie", "series"), library("mixed").mediaScopes(showAudiobooks = true))
    }
}
