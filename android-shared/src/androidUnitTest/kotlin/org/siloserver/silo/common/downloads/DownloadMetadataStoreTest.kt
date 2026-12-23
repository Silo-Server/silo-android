package org.siloserver.silo.common.downloads

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.OfflineSubtitleFile
import org.siloserver.silo.model.download.OfflineTrackInfo
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.LeafItemUserData
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Room-backed download metadata: what survives a row, and which row owns a file slot. */
@RunWith(RobolectricTestRunner::class)
class DownloadMetadataStoreTest {

    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        SiloDatabase::class.java,
    ).allowMainThreadQueries().build()

    private val store = DownloadMetadataStore(db)

    @AfterTest
    fun tearDown() = db.close()

    private fun stubSidecar(fileId: Int): DownloadSidecar =
        DownloadSidecar(
            record = DownloadRecord(
                id = "dl-$fileId",
                contentId = "tt$fileId",
                mediaFileId = fileId,
                fileSize = 1024,
                bytesSent = 1024,
                kind = "queued",
                status = "completed",
                createdAt = "2026-05-24T00:00:00Z",
            ),
            title = "Title $fileId",
            posterUrl = "https://example/p$fileId.jpg",
            updatedAtMs = 1716_500_000_000L,
        )

    @Test
    fun `artwork, watch state and offline tracks survive Room storage`() = runTest {
        for (isStill in listOf(true, false, null)) {
            val sidecar = stubSidecar(7).copy(
                posterIsEpisodeStill = isStill,
                episodeUserData = LeafItemUserData(played = false, isInProgress = true, positionSeconds = 42.0),
                offlineTracks = OfflineTrackInfo(
                    audioTracks = listOf(
                        AudioTrack(index = 0, language = "eng", codec = "aac", channels = 2, isDefault = true),
                        AudioTrack(index = 1, language = "jpn", codec = "aac", channels = 2),
                    ),
                    selectedAudioTrackIndex = 1,
                    subtitles = listOf(
                        OfflineSubtitleFile(path = "/data/subs/0.ass", format = "ass", language = "eng", forced = true),
                    ),
                ),
                offlinePosterPath = "/data/download-assets/srv/prof/42/artwork/poster",
                offlineSeriesPosterPath = "/data/download-assets/srv/prof/42/artwork/series_poster",
                seriesPosterThumbhash = "SERIES",
            )
            store.writeSidecar("srv1", "acct", "profA", sidecar)
            assertEquals(sidecar, store.readSidecar("srv1", "acct", "profA", 7))
        }
    }

    @Test fun `old deletion cannot erase a replacement in the same file slot`() = runTest {
        val old = stubSidecar(7)
        val replacement = old.copy(record = old.record.copy(id = "replacement"))
        store.writeSidecar("server", "acct", "profile", replacement)
        var deletedBytes = false
        assertFalse(store.completePendingDeletion("server", "acct", "profile", 7, old.record.id) {
            deletedBytes = true; true
        })
        assertFalse(deletedBytes)
        assertEquals(replacement, store.readSidecar("server", "acct", "profile", 7))
    }

    @Test fun `a conditional update leaves a replaced or deleted row as it is`() = runTest {
        val old = stubSidecar(7)
        val replacement = old.copy(record = old.record.copy(id = "replacement"))
        store.writeSidecar("server", "acct", "profile", replacement)
        assertFalse(store.updateSidecarIf("server", "acct", "profile", 7, matches = { it.record.id == old.record.id }) {
            error("A replaced row must not be updated")
        })
        assertEquals(replacement, store.readSidecar("server", "acct", "profile", 7))

        assertTrue(store.updateSidecarIf("server", "acct", "profile", 7, matches = { it.record.id == "replacement" }) {
            it.copy(updatedAtMs = 42)
        })
        assertEquals(42, store.readSidecar("server", "acct", "profile", 7)?.updatedAtMs)

        store.deleteSidecar("server", "acct", "profile", 7)
        assertFalse(store.updateSidecarIf("server", "acct", "profile", 7, matches = { true }) { it })
        assertNull(store.readSidecar("server", "acct", "profile", 7))
    }

    @Test fun `matching cleanup removes metadata only after byte deletion succeeds`() = runTest {
        val row = stubSidecar(7)
        store.writeSidecar("server", "acct", "profile", row)
        assertFalse(store.completePendingDeletion("server", "acct", "profile", 7, row.record.id) { false })
        assertNotNull(store.readSidecar("server", "acct", "profile", 7))
        assertTrue(store.completePendingDeletion("server", "acct", "profile", 7, row.record.id) { true })
        assertNull(store.readSidecar("server", "acct", "profile", 7))
    }

    @Test fun `missing or other profile metadata cannot authorize byte cleanup`() = runTest {
        val row = stubSidecar(7)
        store.writeSidecar("server", "acct", "profile", row)
        assertFalse(store.completePendingDeletion("server", "acct", "other-profile", 7, row.record.id) {
            error("Another profile's bytes must not be touched")
        })
        assertFalse(store.completePendingDeletion("server", "acct", "profile", 8, row.record.id) {
            error("Missing metadata cannot prove byte ownership")
        })
        assertNotNull(store.readSidecar("server", "acct", "profile", 7))
    }
}
