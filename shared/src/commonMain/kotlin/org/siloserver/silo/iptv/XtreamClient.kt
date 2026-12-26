package org.siloserver.silo.iptv

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.delay

/** Metrics emitted for every IPTV HTTP request (never contains credentials). */
data class IptvRequestMetric(
    val accountId: String,
    val endpointName: String,
    val statusCode: Int,
    val bytes: Long,
    val durationMs: Long,
    val errorMessage: String? = null,
)

sealed class XtreamResult<out T> {
    data class Success<T>(val data: T) : XtreamResult<T>()
    data class Error(val message: String, val statusCode: Int? = null) : XtreamResult<Nothing>()
}

/**
 * Polite Xtream Codes Live-TV-only HTTP client.
 *
 * - Accepts only closed [XtreamEndpoint] values (never VOD/Series).
 * - Sends `Accept-Encoding: gzip` and configurable `User-Agent`.
 * - Exponential backoff with Retry-After support on 429 / 5xx / timeout (max 3 retries).
 */
class XtreamClient(
    private val httpClient: HttpClient,
    private val userAgentProvider: () -> String = { "Silo/1.0" },
    private val onMetric: suspend (IptvRequestMetric) -> Unit = {},
) {
    suspend fun getAccountInfo(
        accountId: String,
        credentials: XtreamCredentials,
    ): XtreamResult<XtreamJsonParser.AccountInfo> =
        executeText(accountId, credentials, XtreamEndpoint.AccountInfo) { body ->
            XtreamJsonParser.parseAccountInfo(body)
        }

    suspend fun getLiveCategories(
        accountId: String,
        credentials: XtreamCredentials,
    ): XtreamResult<List<XtreamJsonParser.RawCategory>> =
        executeText(accountId, credentials, XtreamEndpoint.LiveCategories) { body ->
            XtreamJsonParser.parseLiveCategories(body)
        }

    suspend fun getLiveStreams(
        accountId: String,
        credentials: XtreamCredentials,
        categoryId: String? = null,
    ): XtreamResult<List<XtreamJsonParser.RawStream>> =
        executeText(accountId, credentials, XtreamEndpoint.LiveStreams(categoryId)) { body ->
            XtreamJsonParser.parseLiveStreams(body)
        }

    suspend fun getShortEpg(
        accountId: String,
        credentials: XtreamCredentials,
        streamId: Int,
        limit: Int? = 8,
    ): XtreamResult<List<XtreamJsonParser.RawEpgListing>> =
        executeText(accountId, credentials, XtreamEndpoint.ShortEpg(streamId, limit)) { body ->
            XtreamJsonParser.parseEpgListings(body)
        }

    suspend fun getSimpleDataTable(
        accountId: String,
        credentials: XtreamCredentials,
        streamId: Int,
    ): XtreamResult<List<XtreamJsonParser.RawEpgListing>> =
        executeText(accountId, credentials, XtreamEndpoint.SimpleDataTable(streamId)) { body ->
            XtreamJsonParser.parseEpgListings(body)
        }

    private suspend fun <T> executeText(
        accountId: String,
        credentials: XtreamCredentials,
        endpoint: XtreamEndpoint,
        parse: (String) -> T,
    ): XtreamResult<T> {
        val url = endpoint.buildUrl(credentials)
        val backoffMs = longArrayOf(2_000L, 8_000L, 30_000L)
        var lastError = "Unknown IPTV network error"
        var lastCode: Int? = null

        for (attempt in 0..backoffMs.size) {
            val started = System.currentTimeMillis()
            try {
                val response = httpClient.get(url) {
                    header(HttpHeaders.UserAgent, userAgentProvider())
                    header(HttpHeaders.AcceptEncoding, "gzip")
                }
                val code = response.status.value
                val body = response.bodyAsText()
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                onMetric(
                    IptvRequestMetric(
                        accountId = accountId,
                        endpointName = endpoint.logName,
                        statusCode = code,
                        bytes = body.length.toLong(),
                        durationMs = elapsed,
                        errorMessage = if (code in 200..299) null else "HTTP $code",
                    ),
                )

                if (code in 200..299) {
                    return try {
                        XtreamResult.Success(parse(body))
                    } catch (e: Exception) {
                        XtreamResult.Error("Failed to parse ${endpoint.logName}: ${e.message}", code)
                    }
                }

                lastCode = code
                lastError = "Provider returned HTTP $code"
                val retryable = code == 429 || code in 500..599
                if (!retryable || attempt >= backoffMs.size) {
                    return XtreamResult.Error(lastError, code)
                }
                val retryAfterSec = response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()
                val waitMs = if (retryAfterSec != null && retryAfterSec in 1..60) {
                    retryAfterSec * 1000L
                } else {
                    backoffMs[attempt]
                }
                delay(waitMs)
            } catch (e: Exception) {
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                lastError = e.message ?: e::class.simpleName ?: "Network failure"
                onMetric(
                    IptvRequestMetric(
                        accountId = accountId,
                        endpointName = endpoint.logName,
                        statusCode = 0,
                        bytes = 0L,
                        durationMs = elapsed,
                        errorMessage = lastError,
                    ),
                )
                if (attempt >= backoffMs.size) {
                    return XtreamResult.Error(lastError, lastCode)
                }
                delay(backoffMs[attempt])
            }
        }
        return XtreamResult.Error(lastError, lastCode)
    }
}
