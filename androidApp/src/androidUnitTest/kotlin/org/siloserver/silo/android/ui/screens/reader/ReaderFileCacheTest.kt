package org.siloserver.silo.android.ui.screens.reader

import org.siloserver.silo.common.io.ContentLimitExceeded
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReaderFileCacheTest {
    @Test
    fun `remote cache separates profiles and login incarnations`() {
        val scope = org.siloserver.silo.network.AuthScopeSnapshot("server", "profile", "https://reader.example", null)
        val authority = org.siloserver.silo.network.DurableLoginAuthority("login-one", scope)
        val url = "https://reader.example/api/v2/ebooks/book/files/7/read"
        val first = readerRemoteCacheFileName(url, authority, "pdf")
        assertFalse(first == readerRemoteCacheFileName(url, authority.copy(loginId = "login-two"), "pdf"))
        assertFalse(first == readerRemoteCacheFileName(url, authority.copy(scope = scope.copy(profileId = "other")), "pdf"))
        assertEquals(first, readerRemoteCacheFileName(url, authority.copy(scope = scope.copy(identityGeneration = 8)), "pdf"))
    }

    @Test
    fun `failed fetch leaves no cached file and no tmp residue`() {
        val cacheDir = newCacheDir()

        assertFailsWith<IOException> {
            cacheReaderFile(cacheDir, "abc.pdf") { out ->
                out.write("trunc".toByteArray())
                throw IOException("connection reset")
            }
        }

        assertFalse(
            File(cacheDir, "abc.pdf").exists(),
            "truncated download must not poison the cache",
        )
        assertTrue(cacheDir.listFiles()?.none { it.name.endsWith(".tmp") } ?: true, "no .tmp residue expected")
    }

    @Test
    fun `reader copy rejects limit plus one and removes partial files`() {
        val cacheDir = newCacheDir()

        assertFailsWith<ContentLimitExceeded> {
            cacheReaderFile(cacheDir, "oversize.pdf") { out ->
                ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5))
                    .copyReaderInputTo(out, maxBytes = 4)
            }
        }

        assertFalse(File(cacheDir, "oversize.pdf").exists())
        assertTrue(cacheDir.listFiles().isNullOrEmpty(), "no partial reader files expected")
    }

    @Test
    fun `invalid existing cache entry is deleted and refetched when validator rejects it`() {
        val cacheDir = newCacheDir()
        File(cacheDir, "abc.epub").writeText("not an epub")

        val result = cacheReaderFile(
            cacheDir = cacheDir,
            fileName = "abc.epub",
            validate = { it.readText() == "valid epub" },
        ) { out ->
            out.write("valid epub".toByteArray())
        }

        assertEquals("valid epub", result.readText())
    }

    private fun newCacheDir(): File =
        Files.createTempDirectory("reader-cache").toFile().apply { deleteOnExit() }
}
