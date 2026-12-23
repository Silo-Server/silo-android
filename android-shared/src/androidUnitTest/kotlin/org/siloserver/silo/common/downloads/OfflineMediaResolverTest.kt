package org.siloserver.silo.common.downloads

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The resolver now reads metadata from Room ([DownloadMetadataStore]) and bytes
 * from disk ([DownloadStorage]). Each scenario writes BOTH a metadata row and the
 * actual file, because [OfflineMediaResolver] requires both to surface a download.
 */
@RunWith(RobolectricTestRunner::class)
class OfflineMediaResolverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        SiloDatabase::class.java,
    ).allowMainThreadQueries().build()

    private val metadata = DownloadMetadataStore(db)

    @AfterTest
    fun tearDown() = db.close()

    private fun newStorage() = DownloadStorage(tmp.newFolder("filesDir"))

    // Importer points at an empty dir → awaitImport is a no-op; these tests
    // populate Room directly via `metadata`.
    private fun resolver(storage: DownloadStorage) =
        OfflineMediaResolver(metadata, storage, LegacyDownloadImporter(tmp.newFolder(), db))

    @Test
    fun `findLocalMedia ignores incomplete downloads`() = runTest {
        val storage = newStorage()
        storage.prepareWrite("srv1", "acct", "profA", 42, fileName = "Novel.epub").writeTargetBytes(ByteArray(10))
        metadata.writeSidecar(
            "srv1",
            "acct",
            "profA",
            sidecar(42, contentId = "book-1", status = "downloading", fileName = "Novel.epub"),
        )

        assertNull(resolver(storage).findLocalMedia("srv1", "acct", "profA", "book-1", requestedFileId = 42))
    }

    @Test
    fun `findLocalMedia stays inside the requested server profile scope`() = runTest {
        val storage = newStorage()
        storage.writeCompleted("srv1", "profA", 42, "Wrong.epub")
        metadata.writeSidecar("srv1", "acct", "profA", sidecar(42, contentId = "book-1", fileName = "Wrong.epub"))
        storage.writeCompleted("srv1", "profB", 42, "Right.epub")
        metadata.writeSidecar("srv1", "acct", "profB", sidecar(42, contentId = "book-1", fileName = "Right.epub"))

        val media = resolver(storage).findLocalMedia(
            serverId = "srv1",
            accountId = "acct",
            profileId = "profB",
            contentId = "book-1",
            requestedFileId = 42,
        )

        assertEquals("profB", media?.profileId)
        assertEquals("Right.epub", media?.displayName)
    }

    private fun sidecar(
        fileId: Int,
        contentId: String,
        status: String = "completed",
        fileName: String,
    ): DownloadSidecar =
        DownloadSidecar(
            record = DownloadRecord(
                id = "dl-$fileId",
                contentId = contentId,
                mediaFileId = fileId,
                fileSize = 10,
                bytesSent = 10,
                kind = "queued",
                status = status,
                createdAt = "2026-06-09T00:00:00Z",
            ),
            title = "Title",
            fileName = fileName,
            container = fileName.substringAfterLast('.', missingDelimiterValue = ""),
            updatedAtMs = 1L,
        )

    private fun DownloadTarget.writeTargetBytes(bytes: ByteArray) {
        openOutputStream().use { it.write(bytes) }
    }

    private fun DownloadStorage.writeCompleted(
        serverId: String,
        profileId: String,
        fileId: Int,
        fileName: String,
    ) {
        val target = prepareWrite(serverId, "acct", profileId, fileId, fileName = fileName)
        target.writeTargetBytes(ByteArray(10))
        completeWrite(target.uriString)
    }
}
