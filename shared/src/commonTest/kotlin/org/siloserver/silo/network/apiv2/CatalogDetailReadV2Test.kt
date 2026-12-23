package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.*
import kotlin.test.*

class CatalogDetailReadV2Test {
    private fun client(body: String) = HttpClient(MockEngine {
        respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
    })
    private fun detail(fileId: String) = """{"content_id":"m1","type":"movie","title":"Film","cast":[],"crew":[],"subtitles":[],"versions":[{"file_id":$fileId}],"user_data":{"last_file_id":"42"},"intro":{"start":1.5,"end":9.5}}"""

    @Test fun detailProjectsPlaybackVariantsAndNestedStringFileIds() = runTest {
        val body = """{
            "content_id":"m1","type":"movie","title":"Film","cast":[],"crew":[],"subtitles":[],
            "versions":[{"file_id":"42","duration":15060,"edition_raw":"Director’s Cut","edition_key":"directors_cut"}],
            "playback_variants":[{
                "variant_id":"directors-cut","edition_raw":"Director’s Cut","edition_key":"directors_cut","part_count":2,"total_duration":15120,"default_file_id":"42",
                "parts":[{"part_index":0,"default_file_id":"42","total_duration":7560,"versions":[{"file_id":"42","duration":7560,"edition_raw":"Director’s Cut","edition_key":"directors_cut"}]}]
            }]
        }"""
        val client = client(body)
        try {
            val result = assertIs<ApiResult.Success<*>>(
                CatalogV2Api(client, ApiV2Gate.Unrestricted).itemDetail("m1"),
            ).data as org.siloserver.silo.model.catalog.ItemDetail
            assertEquals("Director’s Cut", result.versions.single().editionRaw)
            assertEquals("directors_cut", result.versions.single().editionKey)
            val variant = result.playbackVariants.single()
            assertEquals("Director’s Cut", variant.editionRaw)
            assertEquals("directors_cut", variant.editionKey)
            assertEquals("Director’s Cut", variant.parts.single().versions.single().editionRaw)
            assertEquals("directors_cut", variant.parts.single().versions.single().editionKey)
            assertEquals("directors-cut", variant.variantId)
            assertEquals(2, variant.partCount)
            assertEquals(15_120.0, variant.totalDuration)
            assertEquals(42, variant.defaultFileId)
            assertEquals(42, variant.parts.single().defaultFileId)
            assertEquals(42, variant.parts.single().versions.single().fileId)
        } finally { client.close() }
    }

    @Test fun fileIdsRejectOverflowFractionSignsAndNumericWireValues() = runTest {
        for (id in listOf("\"2147483648\"", "\"9223372036854775808\"", "\"1.5\"", "\"+42\"", "\"-1\"", "\"opaque\"", "42")) {
            val client = client(detail(id))
            try { assertFalse(CatalogV2Api(client, ApiV2Gate.Unrestricted).itemDetail("m1") is ApiResult.Success, "Unexpected accepted ID: $id") }
            finally { client.close() }
        }
    }
}
