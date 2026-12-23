package org.siloserver.silo.android.ui.screens.reader

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ComicArchiveLoaderTest {

    @Test
    fun `numeric page names sort in natural numeric order`() {
        val file = createZip(
            "page2.png" to byteArrayOf(2),
            "page10.png" to byteArrayOf(10),
            "page1.png" to byteArrayOf(1),
        )

        val result = ZipFile(file).use(::listComicArchivePages)

        val loaded = assertIs<ComicArchiveLoadResult.Loaded>(result)
        assertEquals(listOf("page1.png", "page2.png", "page10.png"), loaded.pages.map { it.entryName })
    }

    private fun createZip(vararg entries: Pair<String, ByteArray>): File {
        val file = File.createTempFile("comic", ".cbz")
        file.deleteOnExit()
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }
}
