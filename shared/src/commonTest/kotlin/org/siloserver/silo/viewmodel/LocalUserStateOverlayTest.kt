package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.repository.port.LocalContentState
import org.siloserver.silo.repository.port.LocalPlaybackProgress
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalUserStateOverlayTest {

    @Test
    fun `home overlay applies queued local progress whether ahead of the server or behind`() {
        val section = ResolvedSection(
            id = "cw",
            sectionType = "continue_watching",
            title = "Continue Watching",
            items = listOf(
                SectionItem(
                    contentId = "movie-local-ahead",
                    type = "movie",
                    title = "Local Ahead",
                    positionSeconds = 120.0,
                    durationSeconds = 1_000.0,
                ),
                SectionItem(
                    contentId = "movie-server-ahead",
                    type = "movie",
                    title = "Server Ahead",
                    positionSeconds = 500.0,
                    durationSeconds = 1_000.0,
                ),
            ),
        )

        val overlaid = applyLocalStateOverlay(
            sections = listOf(section),
            contentStates = emptyMap(),
            progressStates = mapOf(
                "movie-local-ahead" to LocalPlaybackProgress(
                    fileId = 77,
                    positionSeconds = 300.0,
                    durationSeconds = 1_200.0,
                ),
                "movie-server-ahead" to LocalPlaybackProgress(
                    fileId = 88,
                    positionSeconds = 250.0,
                    durationSeconds = 900.0,
                ),
            ),
            readAtMs = 0L,
        )

        val first = overlaid.single().items[0]
        assertEquals(300.0, first.positionSeconds)
        assertEquals(1_200.0, first.durationSeconds)

        // Local progress is only ever a download position waiting to sync, so it
        // is newer than the server's even when behind it (a rewind offline).
        val second = overlaid.single().items[1]
        assertEquals(250.0, second.positionSeconds)
        assertEquals(900.0, second.durationSeconds)
    }

    @Test
    fun `a local mark gives way once the server has it and has been read since`() {
        val played = MediaItemUserState(played = true, unplayedCount = 3)
        val unwatched = LocalContentState(watched = false, favorite = null, watchedAtMs = 1_000L)

        // Played again after the mark, here or elsewhere, and then read.
        assertEquals(true, played.withLocalContentState(unwatched, readAtMs = 2_000L).played)
        // A read from before the mark can't know of it.
        val before = played.withLocalContentState(unwatched, readAtMs = 500L)
        assertEquals(false, before.played)
        assertEquals(0, before.unplayedCount, "nor count its episodes")
        // Nor can any read while the mark is still waiting to be sent.
        assertEquals(false, played.withLocalContentState(unwatched.copy(watchedPending = true), readAtMs = 2_000L).played)
    }

    @Test
    fun `detail overlay carries local resume point and file id when ahead`() {
        val detail = ItemDetail(
            contentId = "episode-1",
            type = "episode",
            title = "Episode",
            userData = LeafItemUserData(
                positionSeconds = 90.0,
                durationSeconds = 1_000.0,
                lastFileId = 11,
                lastEditionKey = "theatrical",
            ),
        )

        val overlaid = applyLocalPlaybackProgress(
            detail,
            LocalPlaybackProgress(
                fileId = 22,
                positionSeconds = 450.0,
                durationSeconds = 1_100.0,
            ),
        )

        assertEquals(450.0, overlaid.userData?.positionSeconds)
        assertEquals(1_100.0, overlaid.userData?.durationSeconds)
        assertEquals(22, overlaid.userData?.lastFileId)
        // The server's key named file 11's edition; file 22's edition decides now.
        assertEquals(null, overlaid.userData?.lastEditionKey)
        assertEquals(true, overlaid.userData?.isInProgress)
    }
}
