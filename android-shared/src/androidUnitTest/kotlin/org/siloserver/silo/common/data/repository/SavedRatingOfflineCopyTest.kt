package org.siloserver.silo.common.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ArtworkWidths
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.ArtworkSizing
import org.siloserver.silo.repository.CatalogRepository
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A rating the server accepted, against answers and offline copies from before it. */
@RunWith(RobolectricTestRunner::class)
class SavedRatingOfflineCopyTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SiloDatabase::class.java)
        .allowMainThreadQueries().build()
    private var widths = OPEN
    private val artwork = ArtworkSizing({ _, _ -> widths }, null)

    /** The rating in the server's next answer; it can't be reached while this is null. */
    private var answer: (suspend () -> Int?)? = null
    private val client = HttpClient(
        MockEngine {
            val rating = (answer ?: throw IOException("offline"))()
            respond(
                """{"content_id":"$ITEM","type":"movie","title":"A","user_rating":$rating,"cast":[],"crew":[],"subtitles":[],"versions":[]}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    )

    /** The app since its last start: another one shares only what is stored. */
    private fun app() = CatalogRepository(
        CatalogApi(client),
        RoomCatalogCacheRepository(
            db,
            snapshotProvider = { AuthScopeSnapshot("server", "profile", "https://example.invalid", null) },
            artwork = artwork,
        ),
        artwork = artwork,
    )

    private suspend fun CatalogRepository.rating() = assertIs<ApiResult.Success<ItemDetail>>(getItemDetail(ITEM)).data.userRating

    @AfterTest fun close() = db.close()

    @Test
    fun anAnswerFromBeforeASavedRatingCannotBringTheOldOneBack() = runTest {
        for (saved in listOf(9, null)) {
            val app = app()
            for (screen in listOf(FOLDED, OPEN)) {
                widths = screen
                answer = { 4 }
                assertEquals(4, app.rating())
            }
            val asked = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            answer = {
                asked.complete(Unit)
                released.await()
                4
            }
            val page = async { app.rating() }
            asked.await()
            app.recordUserRating(ITEM, saved, 0L)
            released.complete(Unit)
            assertEquals(saved, page.await())

            answer = null
            for (screen in listOf(OPEN, FOLDED)) {
                widths = screen
                assertEquals(saved, app.rating(), "$screen, offline")
                assertEquals(saved, app().rating(), "$screen, offline after a restart")
            }
        }
    }

    private companion object {
        const val ITEM = "movie-1"
        val OPEN = ArtworkWidths(backdrop = 2152)
        val FOLDED = ArtworkWidths(backdrop = 1080)
    }
}
