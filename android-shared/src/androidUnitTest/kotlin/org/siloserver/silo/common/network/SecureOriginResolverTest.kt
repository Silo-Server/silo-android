package org.siloserver.silo.common.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class SecureOriginResolverTest {
    private val requests = mutableListOf<Request>()

    /** Resolves [address] against canned answers: a `Location` for a redirect, a body for a 200, 404 otherwise. */
    private fun resolve(address: String, vararg answers: Pair<String, String>): String? {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request().also { requests += it }
            val answer = answers.toMap()[request.url.toString()]
            val redirects = answer?.contains("://") == true
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("")
                .code(if (redirects) 301 else if (answer != null) 200 else 404)
                .apply { if (redirects) header("Location", answer.orEmpty()) }
                .body(answer.orEmpty().toResponseBody())
                .build()
        }.build()
        return runBlocking { SecureOriginResolver(client).secureOrigin(address) }
    }

    private val identity = """{"server_id":"srv"}"""
    private val path = "/api/v2/system/identity"

    @Test
    fun aRedirectToHttpsOnTheSameHostIsTheAddressToSave() {
        assertEquals(
            "https://silo.example:8443/media",
            resolve(
                "http://silo.example:8080/media/",
                "http://silo.example:8080/media$path" to "https://silo.example:8443/media$path",
                "https://silo.example:8443/media$path" to identity,
            ),
        )
        assertEquals(listOf(null), requests.map { it.header("Authorization") }.distinct())
    }

    /** The password goes to the address this returns. */
    @Test
    fun aRedirectElsewhereIsRefusedBeforeAnythingIsAskedThere() {
        for (target in listOf(
            "https://other.example$path",
            "http://silo.example:81$path",
            "https://silo.example/login",
            "https://silo.example/other$path",
        )) {
            requests.clear()
            assertNull(resolve("http://silo.example", "http://silo.example$path" to target, target to identity), target)
            assertEquals(1, requests.size, target)
        }
    }
}
