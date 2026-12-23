package org.siloserver.silo.common.downloads

import org.siloserver.silo.model.download.DownloadMediaType
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadStorageTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newStorage() = DownloadStorage(tmp.newFolder("filesDir"))

    @Test
    fun `prepareWrite sanitizes unsupported filename characters but keeps extension`() {
        val storage = newStorage()
        val target = storage.prepareWrite("srv1", PRE_ACCOUNT, "profA", 42, fileName = "../bad:name?.pdf")

        assertEquals("bad_name_.pdf", target.displayName)
    }

    @Test
    fun `staged download completion survives file backed store recreation`() {
        val publicRoot = tmp.newFolder("public")
        val firstStorage = DownloadStorage(
            baseDir = tmp.newFolder("first-files"),
            publicStore = FileBackedPublicDownloadStore(publicRoot),
        )
        val target = firstStorage.prepareWrite("srv1", PRE_ACCOUNT, "profA", 42, fileName = "The Book.epub")
        target.writeTargetBytes(ByteArray(10))

        val recreatedStorage = DownloadStorage(
            baseDir = tmp.newFolder("second-files"),
            publicStore = FileBackedPublicDownloadStore(publicRoot),
        )
        val completedUri = recreatedStorage.completeWrite(target.uriString)

        assertEquals(null, URI(completedUri).fragment)
        assertEquals("The Book.epub", File(URI(completedUri)).name)
        assertEquals(10L, File(URI(completedUri)).length())
    }

    @Test
    fun `deleteAllForServer wipes everything under a server`() {
        val storage = newStorage()
        storage.prepareWrite("srv1", PRE_ACCOUNT, "profA", 1, fileName = "One.mkv", mediaType = DownloadMediaType.Movie.wire)
            .writeTargetBytes(ByteArray(10))
        storage.prepareWrite("srv1", PRE_ACCOUNT, "profB", 2, fileName = "Two.m4b", mediaType = DownloadMediaType.Audiobook.wire)
            .writeTargetBytes(ByteArray(10))
        storage.prepareWrite("srv2", PRE_ACCOUNT, "profA", 3, fileName = "Three.epub", mediaType = DownloadMediaType.Ebook.wire)
            .writeTargetBytes(ByteArray(10))

        assertTrue(storage.deleteAllForServer("srv1"))
        assertFalse(storage.exists("srv1", PRE_ACCOUNT, "profA", 1))
        assertFalse(storage.exists("srv1", PRE_ACCOUNT, "profB", 2))
        assertTrue(storage.exists("srv2", PRE_ACCOUNT, "profA", 3))
    }

    @Test
    fun `identity segments are encoded and remain under the collection root`() {
        val downloadsRoot = tmp.newFolder("public-downloads")
        val storage = DownloadStorage(
            baseDir = tmp.newFolder("filesDir"),
            publicStore = FileBackedPublicDownloadStore(downloadsRoot),
        )

        val target = storage.prepareWrite("../server", PRE_ACCOUNT, "profile/name", 9, fileName = "Book.epub")
        target.writeTargetBytes(ByteArray(10))
        val file = storage.locateLocalFile("../server", PRE_ACCOUNT, "profile/name", 9)

        assertTrue(file != null)
        assertTrue(file.canonicalPath.startsWith(downloadsRoot.canonicalPath + File.separator))
        assertFalse(file.path.contains("../server"))
        assertFalse(file.path.contains("profile/name"))
    }

    @Test
    fun `recursive scoped deletion cannot touch a sentinel outside the collection root`() {
        val parent = tmp.newFolder("parent")
        val downloadsRoot = File(parent, "public").apply { mkdirs() }
        val sentinel = File(parent, "sentinel.txt").apply { writeText("keep") }
        val storage = DownloadStorage(
            baseDir = tmp.newFolder("filesDir"),
            publicStore = FileBackedPublicDownloadStore(downloadsRoot),
        )

        assertFalse(storage.deleteAllForServer(".."))
        assertTrue(sentinel.isFile)
        assertEquals("keep", sentinel.readText())
    }

    @Test
    fun `recursive deletion does not follow a symlink outside the collection root`() {
        val parent = tmp.newFolder("parent")
        val downloadsRoot = File(parent, "public")
        val serverDir = File(downloadsRoot, "Downloads/srv1/profile/1").apply { mkdirs() }
        val outside = File(parent, "outside").apply { mkdirs() }
        val sentinel = File(outside, "sentinel.txt").apply { writeText("keep") }
        Files.createSymbolicLink(File(serverDir, "linked-outside").toPath(), outside.toPath())
        val storage = DownloadStorage(
            baseDir = tmp.newFolder("filesDir"),
            publicStore = FileBackedPublicDownloadStore(downloadsRoot),
        )

        assertTrue(storage.deleteAllForServer("srv1"))
        assertTrue(sentinel.isFile)
        assertEquals("keep", sentinel.readText())
    }

    @Test
    fun `contained legacy download remains readable and migrates after completed update`() {
        val downloadsRoot = tmp.newFolder("public-downloads")
        val legacyDir = File(downloadsRoot, "Downloads/server id/profile%id/42").apply { mkdirs() }
        val legacyFile = File(legacyDir, "Legacy.epub").apply { writeBytes(ByteArray(7)) }
        val storage = DownloadStorage(
            baseDir = tmp.newFolder("filesDir"),
            publicStore = FileBackedPublicDownloadStore(downloadsRoot),
        )

        assertEquals(legacyFile.canonicalFile, storage.locateLocalFile("server id", PRE_ACCOUNT, "profile%id", 42)?.canonicalFile)

        val target = storage.prepareWrite("server id", PRE_ACCOUNT, "profile%id", 42, fileName = "Updated.epub")
        target.writeTargetBytes(ByteArray(11))
        assertTrue(legacyFile.isFile)

        storage.completeWrite(target.uriString)

        assertFalse(legacyDir.exists())
        assertEquals("Updated.epub", storage.locateLocalFile("server id", PRE_ACCOUNT, "profile%id", 42)?.name)
        assertEquals(11L, storage.locateLocalFile("server id", PRE_ACCOUNT, "profile%id", 42)?.length())
    }

    @Test
    fun `replacement keeps old collection bytes until the new write completes`() {
        val storage = newStorage()
        val old = storage.prepareWrite(
            "srv1",
            PRE_ACCOUNT,
            "profA",
            42,
            fileName = "Old.mkv",
            mediaType = DownloadMediaType.Movie.wire,
        )
        old.writeTargetBytes(ByteArray(7))
        storage.completeWrite(old.uriString)
        val oldFile = checkNotNull(storage.locateLocalFile("srv1", PRE_ACCOUNT, "profA", 42))

        val replacement = storage.prepareWrite(
            "srv1",
            PRE_ACCOUNT,
            "profA",
            42,
            fileName = "New.epub",
            mediaType = DownloadMediaType.Ebook.wire,
        )
        replacement.writeTargetBytes(ByteArray(11))
        assertTrue(oldFile.isFile)

        storage.completeWrite(replacement.uriString)

        assertFalse(oldFile.exists())
        assertEquals("New.epub", storage.locateLocalFile("srv1", PRE_ACCOUNT, "profA", 42)?.name)
    }

    @Test
    fun `media store prefix pattern escapes percent underscore and escape character`() {
        assertEquals("a\\%b\\_c\\\\d", escapeMediaStoreLike("a%b_c\\d"))

        val pattern = mediaStoreRelativePathPrefix(
            PublicDownloadCollection.Downloads,
            listOf("_", "profile_name"),
        )
        assertEquals("Download/Silo/\\_/profile\\_name/%", pattern)
    }

    private companion object {
        // The empty account id is the pre-account layout `<server>/<profile>/<fileId>`,
        // which the path assertions here describe.
        const val PRE_ACCOUNT = ""
    }

    private fun DownloadTarget.writeTargetBytes(bytes: ByteArray) {
        openOutputStream().use { it.write(bytes) }
    }
}
