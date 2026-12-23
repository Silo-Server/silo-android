package org.siloserver.silo.android.ui.screens.reader

import org.siloserver.silo.common.io.ContentLimitExceeded
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EpubBookTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `open rejects zip entries that escape the unpack directory`() {
        val epub = tmp.newFile("bad.epub")
        writeEpub(
            epub,
            chapters = mapOf("OEBPS/chapter.xhtml" to "<html><body>Safe</body></html>"),
            extraEntries = mapOf("../escaped.txt" to "owned"),
        )

        assertFailsWith<IllegalArgumentException> {
            EpubBook.open(epub, tmp.root)
        }
        assertFalse(File(tmp.root, "escaped.txt").exists())
        assertNoPartialExtraction()
    }

    @Test
    fun `open refreshes unpacked cache when epub file changes at same path`() {
        val epub = tmp.newFile("changing.epub")
        writeEpub(epub, chapters = mapOf("OEBPS/chapter.xhtml" to "<html><body>Old</body></html>"))
        EpubBook.open(epub, tmp.root)

        writeEpub(epub, chapters = mapOf("OEBPS/chapter.xhtml" to "<html><body>New</body></html>"))
        val reopened = EpubBook.open(epub, tmp.root)

        assertEquals("<html><body>New</body></html>", reopened.readChapterHtml("chapter.xhtml"))
    }

    @Test
    fun `open parses non self closing manifest items`() {
        val epub = tmp.newFile("non-self-closing.epub")
        writeEpub(
            epub,
            chapters = mapOf("OEBPS/chapter.xhtml" to "<html><body>Chapter</body></html>"),
            selfClosingManifestItem = false,
        )

        val book = EpubBook.open(epub, tmp.root)

        assertEquals(listOf("chapter.xhtml"), book.spine)
        assertEquals("<html><body>Chapter</body></html>", book.readChapterHtml("chapter.xhtml"))
    }

    @Test
    fun `open rejects total byte limit plus one and removes partial directory`() {
        val epub = tmp.newFile("large-total.epub")
        writeEpub(epub, chapters = mapOf("OEBPS/chapter.xhtml" to "chapter"))
        val totalBytes = zipEntries(epub).sumOf { it.size }

        assertFailsWith<ContentLimitExceeded> {
            EpubBook.open(
                epub,
                tmp.root,
                limitsFor(epub).copy(maxTotalBytes = totalBytes - 1),
            )
        }

        assertNoPartialExtraction()
    }

    @Test
    fun `open rejects compression ratio over limit and removes partial directory`() {
        val epub = tmp.newFile("ratio-bomb.epub")
        writeEpub(
            epub,
            chapters = mapOf("OEBPS/chapter.xhtml" to "A".repeat(4096)),
        )

        assertFailsWith<ContentLimitExceeded> {
            EpubBook.open(
                epub,
                tmp.root,
                limitsFor(epub).copy(maxCompressionRatio = 1),
            )
        }

        assertNoPartialExtraction()
    }

    private fun writeEpub(
        target: File,
        chapters: Map<String, String>,
        extraEntries: Map<String, String> = emptyMap(),
        selfClosingManifestItem: Boolean = true,
    ) {
        val manifestItem = if (selfClosingManifestItem) {
            """<item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/>"""
        } else {
            """<item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"></item>"""
        }
        ZipOutputStream(target.outputStream()).use { zip ->
            zip.writeTextEntry(
                "META-INF/container.xml",
                """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""",
            )
            zip.writeTextEntry(
                "OEBPS/content.opf",
                """
                <package>
                  <manifest>
                    $manifestItem
                  </manifest>
                  <spine>
                    <itemref idref="chapter"/>
                  </spine>
                </package>
                """.trimIndent(),
            )
            chapters.forEach { (name, body) -> zip.writeTextEntry(name, body) }
            extraEntries.forEach { (name, body) -> zip.writeTextEntry(name, body) }
        }
    }

    private fun ZipOutputStream.writeTextEntry(name: String, body: String) {
        putNextEntry(ZipEntry(name))
        write(body.toByteArray())
        closeEntry()
    }

    private fun zipEntries(epub: File): List<ZipEntry> =
        ZipFile(epub).use { it.entries().toList() }

    private fun limitsFor(epub: File): EpubExtractionLimits {
        val entries = zipEntries(epub)
        return EpubExtractionLimits(
            maxEntries = entries.size + 1,
            maxEntryBytes = entries.maxOf { it.size } + 1,
            maxTotalBytes = entries.sumOf { it.size } + 1,
            maxCompressionRatio = Long.MAX_VALUE,
        )
    }

    private fun assertNoPartialExtraction() {
        val readerCache = File(tmp.root, "readers")
        assertTrue(
            readerCache.listFiles().orEmpty().none {
                it.name.startsWith("epub-") || ".tmp-" in it.name
            },
            "no partial EPUB extraction expected",
        )
    }
}
