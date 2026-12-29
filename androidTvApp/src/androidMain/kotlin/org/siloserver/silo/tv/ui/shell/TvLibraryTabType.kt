package org.siloserver.silo.tv.ui.shell

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LocalMovies
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Tv
import androidx.compose.ui.graphics.vector.ImageVector
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.book.BookFormats
import org.siloserver.silo.model.navigation.holdsAudiobooks
import org.siloserver.silo.model.navigation.holdsBothBookFormats
import org.siloserver.silo.model.personal.UserLibrary

/**
 * A library content type that can surface as a root tab (Skyline §3.1).
 *
 * Tabs represent *types*, not individual server libraries — a type's tab
 * appears only when the active profile can see at least one library of that
 * type. Mirrors tvOS `TVLibraryTabType` (titles, icons, libraries header,
 * and the [matches] classification rule).
 *
 * Classification reuses the shared [org.siloserver.silo.model.navigation]
 * library-type string sets so Android and the type→MediaMode mapping stay in
 * lockstep; nothing here hardcodes raw type strings except the two type names
 * (`movies`/`music`) tvOS itself special-cases.
 */
enum class TvLibraryTabType {
    Movies,
    Series,
    Music,
    Audiobooks;

    /** Top-bar tab label / cascade context title. */
    @get:StringRes
    val titleRes: Int
        get() = when (this) {
            Movies -> CommonR.string.topBar_movies
            Series -> CommonR.string.topBar_series
            Music -> CommonR.string.topBar_music
            Audiobooks -> CommonR.string.topBar_audiobooks
        }

    /** The empty state when the profile can see no library of this type. */
    @get:StringRes
    val noLibrariesRes: Int
        get() = when (this) {
            Movies -> CommonR.string.shell_library_noMovies
            Series -> CommonR.string.shell_library_noSeries
            Music -> CommonR.string.shell_library_noMusic
            Audiobooks -> CommonR.string.shell_library_noAudiobooks
        }

    /**
     * Quiet type-cue glyph for a library row in the cascade level-1 panel
     * (§5.3). Drawn from the same icon set [org.siloserver.silo.tv.ui.screens.libraries]
     * already uses; `MusicNote` is the closest available stand-in for tvOS's
     * `music.note`.
     */
    val icon: ImageVector
        get() = when (this) {
            Movies -> Icons.Filled.LocalMovies
            Series -> Icons.Filled.Tv
            Music -> Icons.Filled.MusicNote
            Audiobooks -> Icons.Filled.Headphones
        }

    /**
     * Whether a server [library] belongs under this tab. Mirrors tvOS
     * `TVLibraryTabType.matches`:
     * - Movies → the `movies` video type.
     * - Series → series/show video types.
     * - Music → the `music` audio type.
     * - Audiobooks → libraries that hold audiobooks, with or without ebooks.
     */
    fun matches(library: UserLibrary): Boolean {
        val type = library.type.trim().lowercase()
        return when (this) {
            Movies -> type in MOVIE_TYPES || type == "mixed"
            Series -> type in SERIES_TYPES || type == "mixed"
            Music -> type in MUSIC_TYPES
            Audiobooks -> library.holdsAudiobooks
        }
    }

    /**
     * What of the library this tab shows, or null for all of it. A mixed source
     * keeps its server identity while each video tab has its own view, and a
     * library that also has ebooks shows only its books with an audiobook.
     */
    fun mediaScope(library: UserLibrary): String? = when {
        this == Audiobooks && library.holdsBothBookFormats -> BookFormats.AUDIOBOOK
        !library.type.trim().equals("mixed", ignoreCase = true) -> null
        this == Movies -> "movie"
        this == Series -> "series"
        else -> null
    }

    companion object {
        // Subsets of the shared videoLibraryTypes set, split by tvOS's
        // movies-vs-series tab distinction (which the shared set doesn't make).
        // Movies also absorbs the generic "video" type so a video library can
        // never be orphaned without a tab (tvOS matches "movies" exactly and
        // would leave a bare "video" library unreachable — we don't).
        private val MOVIE_TYPES = setOf("movie", "movies", "video")
        private val SERIES_TYPES = setOf("series", "show", "shows", "tv")

        // The audio side of the shared audioLibraryTypes set, minus the
        // audiobook-like types which surface under their own tab.
        private val MUSIC_TYPES = setOf("music", "album", "albums", "artist", "artists", "audio")
    }
}
