package org.siloserver.silo.common.downloads

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.entity.DirtyOperationEntity
import org.siloserver.silo.common.data.db.entity.UserItemStateEntity
import org.siloserver.silo.common.downloads.DownloadEnqueuer.CancelScope
import org.siloserver.silo.common.player.ActivePlaybackFile
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Nobody confirms this deletion, so each reason to keep a file is checked against the real tables and files. */
@RunWith(RobolectricTestRunner::class)
class WatchedEpisodeFilesTest {
    @get:Rule val folder = TemporaryFolder()

    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SiloDatabase::class.java)
        .allowMainThreadQueries().build()
    private val metadata = DownloadMetadataStore(db)
    private val storage by lazy { DownloadStorage(folder.root) }
    private val files by lazy { WatchedEpisodeFiles(db, metadata, storage) }
    private val owner = CancelScope("server", "profile", "account")
    private val episode = DownloadSidecar(
        record = DownloadRecord(
            id = "download", contentId = "episode", mediaFileId = 7, fileSize = 3, bytesSent = 3, kind = "queued",
            status = "completed", createdAt = "2026-01-01T00:00:00Z", revision = 1, batchId = "monitor",
        ),
        title = "Series", updatedAtMs = 1, savedAtMs = SAVED,
    )

    @AfterTest
    fun tearDown() {
        ActivePlaybackFile.set(null)
        db.close()
    }

    @Test
    fun `a watched file may go only when nothing speaks for keeping it`() = runTest {
        save(episode)
        assertFalse(mayDelete(finishedAtMs = SAVED), "finished before this copy was saved")
        assertFalse(mayDelete(episode.copy(savedAtMs = null)), "nobody knows when it was saved")

        ActivePlaybackFile.set(7)
        assertFalse(mayDelete(), "it is playing")
        ActivePlaybackFile.set(null)

        save(episode.copy(savedAtMs = SAVED + 5))
        assertFalse(mayDelete(), "downloaded again since the server was asked")
        save(episode.copy(record = episode.record.copy(id = "another")))
        assertFalse(mayDelete(), "replaced by another download of the same file")
        save(episode.copy(record = episode.record.copy(batchId = null)))
        assertFalse(mayDelete(), "downloaded by hand meanwhile")
        save(episode)

        val waiting = db.dirtyOperationDao().insert(position())
        assertFalse(mayDelete(), "a position waits to be sent")
        db.dirtyOperationDao().deleteById(waiting)

        // Sent and accepted, but the server doesn't keep a position this early.
        playedHere(seconds = 60.0, of = 2_700.0)
        assertFalse(mayDelete(), "started again here after it was finished")
        assertFalse(mayDelete(finishedAtMs = SAVED + 500, bootedAtMs = 600), "started again here, on a clock that was behind")
        assertTrue(mayDelete(finishedAtMs = SAVED + 500), "watched halfway here, then finished on another device")
        playedHere(seconds = 60.0, of = 2_700.0, elapsedMs = null)
        assertFalse(mayDelete(finishedAtMs = SAVED + 500), "nobody knows when it was played here")
        playedHere(seconds = 60.0, of = null)
        assertFalse(mayDelete(), "nobody knows how far 60 seconds are")
        playedHere(seconds = 2_690.0, of = 2_700.0)

        assertTrue(mayDelete())
        storage.delete(owner.serverId, owner.accountId, owner.profileId, 7)
        assertFalse(mayDelete(), "a file that can't be found can be on storage that is away")
    }

    private suspend fun mayDelete(asked: DownloadSidecar = episode, finishedAtMs: Long = SAVED + 1, bootedAtMs: Long = 0) =
        files.mayDelete(owner, asked, finishedAtMs, askedAtMs = SAVED + 3, bootedAtMs)

    /** A position from after the finish, which the server has. */
    private suspend fun playedHere(seconds: Double, of: Double?, elapsedMs: Long? = SAVED + 2) = db.userItemStateDao().upsert(
        UserItemStateEntity(
            serverId = owner.serverId, accountId = owner.accountId, profileId = owner.profileId, contentId = "episode", fileId = 7,
            positionSeconds = seconds, durationSeconds = of, audioFingerprint = null, subtitleFingerprint = null, cfi = null,
            readProgress = null, clientUpdatedAtMs = SAVED + 2, serverUpdatedAtMs = SAVED + 2, positionUpdatedAtMs = SAVED + 2,
            positionElapsedMs = elapsedMs,
        ),
    )

    private suspend fun save(row: DownloadSidecar) {
        metadata.writeSidecar(owner.serverId, owner.accountId, owner.profileId, row)
        if (storage.exists(owner.serverId, owner.accountId, owner.profileId, 7)) return
        val target = storage.prepareWrite(owner.serverId, owner.accountId, owner.profileId, 7, "episode.mkv", "mkv", "tvshow")
        target.openOutputStream().use { it.write(byteArrayOf(1, 2, 3)) }
        storage.completeWrite(target.uriString)
    }

    private fun position() = DirtyOperationEntity(
        opKind = "SET_POSITION", serverId = owner.serverId, accountId = owner.accountId, profileId = owner.profileId,
        targetContentId = "episode", targetFileId = 7, coalesceKey = "key", idempotencyKey = "id", opVersion = 2,
        payloadJson = "{}", state = "pending", createdAtMs = SAVED,
    )

    private companion object {
        const val SAVED = 1_000L
    }
}
