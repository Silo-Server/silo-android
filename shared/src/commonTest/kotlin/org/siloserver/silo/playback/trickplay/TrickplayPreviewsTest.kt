package org.siloserver.silo.playback.trickplay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class TrickplayPreviewsTest {
    private val target = TrickplayTarget(contentId = "movie:heat-1995", fileId = 42)

    /** Four sheets of 2 x 1 thumbnails, 10 seconds each: thumbnail i is on sheet i / 2. */
    private fun manifest(signature: String = "a") = TrickplayManifest(
        fileId = 42, intervalMs = 10_000, thumbnailWidth = 20, thumbnailHeight = 20,
        columns = 2, rows = 1, count = 8,
        sheetUrls = List(4) { "https://silo.example/s/$it.jpg?sig=$signature" },
        expiresAtEpochMs = Long.MAX_VALUE,
    )

    private class FakeManifests(var answer: ApiResult<TrickplayManifest>) : TrickplayManifestSource {
        val reads = mutableListOf<TrickplayTarget>()
        override suspend fun manifest(target: TrickplayTarget): ApiResult<TrickplayManifest> {
            reads += target
            return answer
        }
    }

    private class FakeSheets : TrickplaySheetSource {
        val requests = mutableListOf<String>()
        var answer: (String) -> TrickplaySheet = { TrickplaySheet.Loaded(it.encodeToByteArray()) }
        /** When set, downloads wait for it before answering. */
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun sheet(url: String): TrickplaySheet {
            requests += url
            gate?.await()
            return answer(url)
        }
        fun sheetsRequested() = requests.map { it.substringAfter("/s/").substringBefore(".jpg").toInt() }
    }

    private var decodes = 0

    /** "sheet URL#x,y": which sheet a thumbnail was cut from, and where. */
    private val decoder = TrickplayTileDecoder { bytes, tile, _ ->
        decodes++
        "${bytes.decodeToString()}#${tile.x},${tile.y}"
    }

    private fun TestScope.previews(manifests: FakeManifests, sheets: FakeSheets, sheetCacheBytes: Long = 1_000_000) =
        TrickplayPreviews(manifests, sheets, decoder, backgroundScope, now = { testScheduler.currentTime }, sheetCacheBytes = sheetCacheBytes)

    @Test
    fun aFailingSheetShowsNoPictureAndIsNotRequestedForEveryScrub() = runTest {
        val sheets = FakeSheets()
        val previews = previews(FakeManifests(ApiResult.Success(manifest())), sheets)
        previews.bind(target)
        runCurrent()
        previews.show(25.0)
        runCurrent()
        assertEquals("https://silo.example/s/1.jpg?sig=a#0,0", previews.thumbnail.value)

        sheets.answer = { url -> if ("/s/0." in url) TrickplaySheet.Failed else TrickplaySheet.Loaded(url.encodeToByteArray()) }
        for (seconds in listOf(0.0, 5.0, 12.0)) {
            previews.show(seconds)
            runCurrent()
            assertNull(previews.thumbnail.value, "no stale picture at ${seconds}s")
        }
        assertEquals(1, sheets.sheetsRequested().count { it == 0 })

        sheets.answer = { TrickplaySheet.Loaded(it.encodeToByteArray()) }
        advanceTimeBy(30_001)
        previews.show(5.0)
        runCurrent()
        assertEquals("https://silo.example/s/0.jpg?sig=a#0,0", previews.thumbnail.value)
    }

    @Test
    fun heldSheetsStayWithinTheCacheBound() = runTest {
        val sheets = FakeSheets()
        // Each fake sheet is its 34-byte URL, so two fit.
        val previews = previews(FakeManifests(ApiResult.Success(manifest())), sheets, sheetCacheBytes = 70)
        previews.bind(target)
        runCurrent()

        for (seconds in listOf(5.0, 45.0, 5.0)) {
            previews.show(seconds)
            runCurrent()
        }

        // Sheets 2 and 3 pushed out 0 and 1, so going back fetches them again.
        assertEquals(listOf(0, 1, 2, 3, 0, 1), sheets.sheetsRequested())
        assertEquals("https://silo.example/s/0.jpg?sig=a#0,0", previews.thumbnail.value)
    }

    @Test
    fun aRefusedSheetRenewsTheManifestAndRetriesWithTheFreshUrl() = runTest {
        val manifests = FakeManifests(ApiResult.Success(manifest(signature = "old")))
        val sheets = FakeSheets().apply {
            answer = { url -> if ("sig=old" in url) TrickplaySheet.Refused else TrickplaySheet.Loaded(url.encodeToByteArray()) }
        }
        val previews = previews(manifests, sheets)
        previews.bind(target)
        runCurrent()
        manifests.answer = ApiResult.Success(manifest(signature = "new"))

        previews.show(5.0)
        runCurrent()

        assertEquals("https://silo.example/s/0.jpg?sig=new#0,0", previews.thumbnail.value)
        assertEquals(2, manifests.reads.size)
        assertEquals(listOf("old", "new"), sheets.requests.filter { "/s/0." in it }.map { it.substringAfter("sig=") })
    }

    @Test
    fun aFileChangeMidScrubAnswersFromTheNewFileOnly() = runTest {
        val manifests = FakeManifests(ApiResult.Success(manifest(signature = "a")))
        val sheets = FakeSheets().apply { gate = CompletableDeferred() }
        val previews = previews(manifests, sheets)
        previews.bind(target)
        runCurrent()
        previews.show(5.0)
        runCurrent()

        // A version switch while the old file's sheet is still downloading.
        manifests.answer = ApiResult.Success(manifest(signature = "b").copy(fileId = 43))
        previews.bind(TrickplayTarget(contentId = "movie:heat-1995", fileId = 43))
        runCurrent()
        sheets.gate!!.complete(Unit)
        runCurrent()

        assertEquals("https://silo.example/s/0.jpg?sig=b#0,0", previews.thumbnail.value)
        assertEquals(1, decodes, "only the new file's sheet was cut")
    }

    @Test
    fun aStillIsCutOnceForAFileAndNeverServedForAnother() = runTest {
        val manifests = FakeManifests(ApiResult.Success(manifest(signature = "a")))
        val previews = previews(manifests, FakeSheets())
        previews.bind(target)
        runCurrent()
        repeat(3) { assertEquals("https://silo.example/s/0.jpg?sig=a#0,0", previews.thumbnailAt(0.0)) }
        assertEquals(1, decodes)

        manifests.answer = ApiResult.Success(manifest(signature = "b").copy(fileId = 43))
        previews.bind(TrickplayTarget(contentId = "movie:heat-1995", fileId = 43))
        assertEquals("https://silo.example/s/0.jpg?sig=b#0,0", previews.thumbnailAt(0.0))
    }
}
