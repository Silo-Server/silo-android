package org.siloserver.silo.common.sync

import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response


/** Refuse paths that the transport would resolve differently from the signed address. */
internal fun httpsAddress(value: String): String = serverAddress(value).also { require(it.startsWith("https://")) }

class SyncJoin private constructor(val address: String, internal val code: String) {
    companion object {
        fun parse(text: String, address: String? = null): SyncJoin {
            require(text.length <= 4096)
            return when {
                text.startsWith("SILOSCANA ") -> scan(text)
                text.startsWith("https://siloserver.org/join#v1.") || text.startsWith("silo://join#v1.") -> {
                    val parts = text.substringAfter("#v1.").split(".")
                    require(parts.size == 2)
                    val url = parts[0].raw().decodeToString(throwOnInvalidSequence = true)
                    parts[1].raw(32)
                    SyncJoin(serverAddress(url), parts[1])
                }
                else -> {
                    val code = text.trim()
                    code.raw(32)
                    SyncJoin(normalizedServerAddress(requireNotNull(address), typed = true), code)
                }
            }
        }

        internal fun scan(text: String): SyncJoin {
            require(text.length <= 331)
            val parts = text.split(" ")
            require(parts.size == 3 && parts[0] == "SILOSCANA" && parts[1].length == 64 && parts[2].length in 2..256)
            fun decode(value: String): ByteArray {
                require(value.length % 2 == 0 && value.all { it in 'A'..'P' })
                return ByteArray(value.length / 2) { ((value[it * 2] - 'A') * 16 + (value[it * 2 + 1] - 'A')).toByte() }
            }
            val url = decode(parts[2]).decodeToString(throwOnInvalidSequence = true)
            return SyncJoin(serverAddress(url), decode(parts[1]).b64())
        }
    }
}

/** Parse RFC 9110 Retry-After delay-seconds or HTTP-date into non-negative seconds. */
internal fun parseRetryAfterSeconds(header: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
    val value = header?.trim()?.takeIf(String::isNotEmpty) ?: return null
    // Callers cap the wait before converting to milliseconds. An overflowing
    // delay must never turn into a short default retry.
    if (value.all { it in '0'..'9' }) return value.toLongOrNull() ?: Long.MAX_VALUE
    return runCatching {
        val targetMillis = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        ((targetMillis - nowMillis + 999L) / 1000L).coerceAtLeast(0L)
    }.getOrNull()
}

class SyncProblem(val status: Int, val problem: String?, val retrySeconds: Long?) : IOException() {
    val isRateLimited: Boolean get() = status == 429
    val isLimitReached: Boolean get() = status == 429 && problem == "limit_reached"
}

internal class SyncResponse(val body: JsonObject, val status: Int, val etag: String?, val peer: String? = null)

internal fun interface SyncTransport {
    suspend fun execute(request: Request): SyncResponse
}

internal val emptyBody = buildJsonObject {}

internal suspend fun SyncTransport.request(
    url: String,
    method: String = "GET",
    body: JsonObject? = null,
    headers: Map<String, String> = emptyMap(),
): SyncResponse {
    val builder = Request.Builder().url(url)
    require(builder.build().isHttps || this is SyncRoute)
    headers.forEach { (name, value) -> builder.header(name, value) }
    return execute(builder.method(method, body?.toString()?.toRequestBody("application/json".toMediaType())).build())
}

/** Sync credentials must stay on the selected service. No cookies, redirects, app interceptors, or HTTP logging. */
internal class SyncHttp(builder: OkHttpClient.Builder = OkHttpClient.Builder()) : SyncTransport {
    private val client = builder
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .readTimeout(35, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    override suspend fun execute(request: Request): SyncResponse = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                try {
                    cont.resume(response.use(::decode))
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            }
        })
    }

    private fun decode(response: Response): SyncResponse {
        val source = response.body?.source()
        require(source == null || !source.request(2_097_153))
        val bytes = source?.readByteArray() ?: byteArrayOf()
        val code = response.code
        if (!response.isSuccessful && code != 304) {
            val error = runCatching { bytes.json() }.getOrNull()
            val problem = error?.optional("type")?.substringAfterLast('/') ?: (error?.get("error") as? JsonObject)?.optional("code")
            // A redirect's Retry-After belongs to the front, not the service: omit it on 3xx.
            val retryAfter = if (code in 300..399) null else parseRetryAfterSeconds(response.header("Retry-After"))
            throw SyncProblem(code, problem, retryAfter)
        }
        val pin = response.handshake?.peerCertificates?.firstOrNull()?.publicKey?.encoded?.hash()?.b64()
        return SyncResponse(if (bytes.isEmpty()) emptyBody else bytes.json(), code, response.header("ETag"), pin)
    }
}
