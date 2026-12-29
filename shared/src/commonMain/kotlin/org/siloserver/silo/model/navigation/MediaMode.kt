package org.siloserver.silo.model.navigation

import org.siloserver.silo.model.book.BookFormats
import org.siloserver.silo.model.personal.UserLibrary

enum class MediaMode(val label: String) {
    Video("Video"),
    Audio("Audio"),
    Reading("Reading"),
}

data class MediaModeCapabilities(
    val modes: List<MediaMode> = emptyList(),
) {
    val hasVideo: Boolean get() = MediaMode.Video in modes
    val hasAudio: Boolean get() = MediaMode.Audio in modes
    val hasReading: Boolean get() = MediaMode.Reading in modes

    fun mobileModes(): List<MediaMode> = modes
    fun tvModes(): List<MediaMode> = modes.filterNot { it == MediaMode.Reading }
}

private val videoLibraryTypes = setOf(
    "movie",
    "movies",
    "series",
    "show",
    "shows",
    "tv",
    "video",
    // A server library holding movies AND series in one folder. Omitting it
    // here did not degrade the library — it erased it: the type mapped to no
    // MediaMode, so the library never reached navigation, search or browse on
    // either platform, with nothing to indicate anything was missing.
    // silo-apple hit the same thing and fixed it in #93.
    "mixed",
)

private val audioLibraryTypes = setOf(
    "music",
    "album",
    "albums",
    "artist",
    "artists",
    "audio",
)

private val ebookLikeLibraryTypes = setOf(
    "ebook",
    "ebooks",
    "comic",
    "comics",
    "manga",
    "reading",
)

private val audiobookLikeLibraryTypes = setOf(
    "audiobook",
    "audiobooks",
)

private fun normalizedLibraryType(type: String?): String? =
    type?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

/** A library of audiobooks, ebooks or both; [UserLibrary.bookFormats] says which. */
fun isBooksLibraryType(type: String?): Boolean =
    normalizedLibraryType(type) == "books"

fun isEbookLikeLibraryType(type: String?): Boolean =
    normalizedLibraryType(type) in ebookLikeLibraryTypes

fun isAudiobookLikeLibraryType(type: String?): Boolean =
    normalizedLibraryType(type) in audiobookLikeLibraryTypes

/** A books library that names no format counts as holding both, so it never disappears. */
private fun UserLibrary.holdsFormat(format: String): Boolean =
    isBooksLibraryType(type) && (format in bookFormats || bookFormats.none { it in knownBookFormats })

private val knownBookFormats = setOf(BookFormats.AUDIOBOOK, BookFormats.EBOOK)

/** Whether there is something to listen to: what Show Audiobooks and Android TV go by. */
val UserLibrary.holdsAudiobooks: Boolean
    get() = isAudiobookLikeLibraryType(type) || holdsFormat(BookFormats.AUDIOBOOK)

/** Whether there is something to read. */
val UserLibrary.holdsEbooks: Boolean
    get() = isEbookLikeLibraryType(type) || holdsFormat(BookFormats.EBOOK)

/** Nothing but audiobooks: what turning Show Audiobooks off hides. A library that also has ebooks stays. */
val UserLibrary.holdsOnlyAudiobooks: Boolean
    get() = holdsAudiobooks && !holdsEbooks

/** A books library with both formats, which its pages can be narrowed to. */
val UserLibrary.holdsBothBookFormats: Boolean
    get() = holdsAudiobooks && holdsEbooks

fun UserLibrary.mobileMediaModes(): Set<MediaMode> = buildSet {
    if (normalizedLibraryType(type) in videoLibraryTypes) add(MediaMode.Video)
    if (normalizedLibraryType(type) in audioLibraryTypes || holdsAudiobooks) add(MediaMode.Audio)
    if (holdsEbooks) add(MediaMode.Reading)
}

/** TV has no reader. */
fun UserLibrary.tvMediaModes(): Set<MediaMode> = mobileMediaModes() - MediaMode.Reading

fun Iterable<UserLibrary>.mobileMediaModeCapabilities(): MediaModeCapabilities =
    mediaModeCapabilitiesUsing { it.mobileMediaModes() }

fun Iterable<UserLibrary>.tvMediaModeCapabilities(): MediaModeCapabilities =
    mediaModeCapabilitiesUsing { it.tvMediaModes() }

private fun Iterable<UserLibrary>.mediaModeCapabilitiesUsing(
    modesOf: (UserLibrary) -> Set<MediaMode>,
): MediaModeCapabilities {
    val present = flatMap(modesOf).toSet()
    return MediaModeCapabilities(
        modes = listOf(MediaMode.Video, MediaMode.Audio, MediaMode.Reading).filter { it in present },
    )
}
