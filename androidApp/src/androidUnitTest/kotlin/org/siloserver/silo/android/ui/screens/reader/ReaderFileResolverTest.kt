package org.siloserver.silo.android.ui.screens.reader

import java.io.File
import java.net.URI
import org.siloserver.silo.network.isSameHttpOrigin
import kotlin.test.Test
import kotlin.test.assertEquals

class ReaderFileResolverTest {

    @Test
    fun `leaves absolute and local reader urls unchanged`() {
        assertEquals(
            "https://cdn.example.test/book.epub",
            resolveReaderRequestUrl("https://cdn.example.test/book.epub", "https://lib.strm.cafe"),
        )
        assertEquals(
            "http://cdn.example.test/book.epub",
            resolveReaderRequestUrl("http://cdn.example.test/book.epub", "https://lib.strm.cafe"),
        )
        assertEquals(
            "file:///storage/emulated/0/Download/Silo/book.epub",
            resolveReaderRequestUrl("file:///storage/emulated/0/Download/Silo/book.epub", "https://lib.strm.cafe"),
        )
        assertEquals(
            "content://media/external/downloads/12",
            resolveReaderRequestUrl("content://media/external/downloads/12", "https://lib.strm.cafe"),
        )
        assertEquals(
            false,
            isSameHttpOrigin(
                "https://lib.strm.cafe",
                resolveReaderRequestUrl("https://cdn.example.test/book.epub", "https://lib.strm.cafe"),
            ),
        )
    }

    @Test
    fun `file reader urls decode encoded local filesystem paths`() {
        val file = File("/storage/emulated/0/Download/Silo/The #1 Book.epub")
        val encodedUrl = URI("file", "", file.path, null).toASCIIString()

        assertEquals(file.path, readerFileFromFileUrl(encodedUrl).path)
    }
}
