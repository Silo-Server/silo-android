package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.catalog.VersionChapter

/**
 * The chapter being heard, or null before the first one starts. [currentIndex]
 * names the first chapter there too, which suits a list but not a title.
 */
fun AudiobookPlayerUiState.chapterPlaying(currentIndex: Int): VersionChapter? =
    chapters.getOrNull(currentIndex)?.takeIf { positionSeconds >= it.startSeconds }

/**
 * The book as the lock screen, notification, cars and headsets show it: its
 * whole length, and the chapter playing. The loaded file's place in the book
 * travels with it, and [SeekIntervalForwardingPlayer] adds that to positions.
 *
 * [chapterName] is null for a book without chapters. Android shows no album on
 * the lock screen, so the chapter stands before the author.
 */
@UnstableApi
fun AudiobookPlayerUiState.mediaMetadata(chapterIndex: Int, chapterName: String?): MediaMetadata =
    MediaMetadata.Builder()
        // Tags the item so session seeks (headset, lock screen) use the
        // audiobook intervals rather than the video ones.
        .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
        .setTitle(title)
        .setArtist(listOfNotNull(chapterName, author ?: narrator).filter { it.isNotBlank() }.joinToString(" · "))
        .setArtworkUri(coverUrl?.takeIf { it.isNotBlank() }?.let(Uri::parse))
        .setDurationMs((durationSeconds * 1000).toLong().takeIf { it > 0 })
        .setExtras(timelineOffsetExtras((streamOffsetSeconds * 1000).toLong()))
        .apply {
            if (chapterName != null) {
                setAlbumTitle(chapterName)
                setTrackNumber(chapterIndex + 1)
                setTotalTrackCount(chapters.size)
            }
        }
        .build()
