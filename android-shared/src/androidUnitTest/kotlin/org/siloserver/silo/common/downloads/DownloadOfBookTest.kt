package org.siloserver.silo.common.downloads

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.repository.RoomCatalogCacheRepository
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.CatalogRepository
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Downloads made before the server had books, once it has them. */
@RunWith(RobolectricTestRunner::class)
class DownloadOfBookTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SiloDatabase::class.java)
        .allowMainThreadQueries().build()
    private val rows = DownloadMetadataStore(db)

    /** The page the server answers with; it can't be reached while this is null. */
    private var page: String? = null
    private val client = HttpClient(MockEngine {
        respond(page ?: throw IOException("offline"), headers = headersOf(HttpHeaders.ContentType, "application/json"))
    })

    /** The app since its last start: another one shares only what is stored. */
    private fun app() = CatalogRepository(
        CatalogApi(client),
        RoomCatalogCacheRepository(db, snapshotProvider = { AuthScopeSnapshot("server", "profile", "https://example.invalid", null) }),
    )

    @AfterTest fun close() = db.close()

    @Test
    fun `an old download opens for its book offline once a page named the book`() = runTest {
        fun page(id: String, fields: String) =
            """{"content_id":"$id",$fields,"title":"Book","cast":[],"crew":[],"subtitles":[],"versions":[]}"""
        save("ebook", file = 1)
        save("audiobook", file = 2)
        save("unfinished", file = 3, type = "audiobook", status = "downloading")
        assertNull(downloadOf("book"))

        // Read from a library, as its pages are, which keeps no copy of the page itself.
        page = page("ebook", """"type":"ebook","work_id":"book"""")
        assertIs<ApiResult.Success<*>>(app().getItemDetail("ebook", libraryId = 4))
        assertEquals("ebook", downloadOf("book"))

        val editions = listOf("ebook" to "ebook", "audiobook" to "audiobook", "unfinished" to "audiobook")
            .joinToString { (id, format) -> """{"content_id":"$id","format":"$format"}""" }
        page = page("book", """"type":"book","book":{"editions":[$editions]}""")
        assertIs<ApiResult.Success<*>>(app().getItemDetail("book", libraryId = 4))
        assertEquals("audiobook", downloadOf("book"))
        assertNull(downloadOf("another book"))
    }

    private suspend fun downloadOf(bookId: String): String? {
        page = null
        return app().downloadOfBook(bookId, rows.listSidecars("server", "", "profile"))?.record?.contentId
    }

    private suspend fun save(id: String, file: Int, type: String = id, status: String = "completed") = rows.writeSidecar(
        "server", "", "profile",
        DownloadSidecar(
            record = DownloadRecord(id = "record $id", contentId = id, mediaFileId = file, kind = "", status = status, createdAt = ""),
            title = "Book", mediaType = type, updatedAtMs = 0,
        ),
    )
}
