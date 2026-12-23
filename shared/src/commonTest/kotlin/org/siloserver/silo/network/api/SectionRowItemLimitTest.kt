package org.siloserver.silo.network.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.HomeSectionsV2Api
import org.siloserver.silo.network.apiv2.LibrarySectionItemsV2Api
import kotlin.test.*

class SectionRowItemLimitTest {
    private val owner = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val sections = """{"sections":[]}"""

    @Test fun serverRejectingTheLimitIsReadAgainWithoutItAndNotAskedAgain() = runTest {
        val unknown = """{"type":"https://siloserver.org/problems/validation_failed","title":"Validation failed","status":422,""" +
            """"errors":[{"location":"query.item_limit","code":"unknown_parameter"}]}"""
        var capabilityReads = 0
        val limits = mutableListOf<String?>()
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v2/home/capabilities" -> {
                    capabilityReads++
                    respond("""{"revision":"r","state":"available","section_item_limit_max":100}""", HttpStatusCode.OK, json)
                }
                else -> {
                    val limit = request.url.parameters["item_limit"]
                    limits += limit
                    if (limit != null) respond(unknown, HttpStatusCode.UnprocessableEntity, headersOf(HttpHeaders.ContentType, "application/problem+json"))
                    else respond(sections, HttpStatusCode.OK, json)
                }
            }
        })
        try {
            val home = HomeSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted)
            val api = SectionApi(client, home = home,
                sectionItems = LibrarySectionItemsV2Api(client, tokens, ApiV2Gate.Unrestricted),
                rowItemLimit = SectionRowItemLimit(home))
            withContext(Dispatchers.Default) {
                assertIs<ApiResult.Success<*>>(api.getHomeSections(owner))
                assertIs<ApiResult.Success<*>>(api.getLibrarySections(7, owner))
            }
        } finally { client.close() }
        assertEquals(1, capabilityReads)
        assertEquals(listOf<String?>("20", null, null), limits)
    }
}
