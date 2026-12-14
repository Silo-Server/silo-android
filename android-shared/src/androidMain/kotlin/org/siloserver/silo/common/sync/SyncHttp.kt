package org.siloserver.silo.common.sync

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response


/** Refuse paths that the transport would resolve differently from the signed address. */
internal fun httpsAddress(value: String): String = serverAddress(value).also { require(it.startsWith("https://")) }

private val addressSegment = Regex("(?:[A-Za-z0-9._~!$&'()*+,;=:@-]|%[0-9A-F]{2})+")

internal fun serverAddress(value: String): String {
    require(value.length in 8..2048 && value.all { it.code in 33..126 })
    val u = value.toHttpUrl()
    require(u.username.isEmpty() && u.password.isEmpty() && u.query == null && u.fragment == null)
    require(!u.host.endsWith('.') && !u.host.contains('%') && u.host.length <= 253)
    if (':' !in u.host) {
        val labels = u.host.split('.')
        require(labels.all { it.length in 1..63 && it.matches(Regex("[a-z0-9_-]+")) })
        if (labels.last().matches(Regex("(?:[0-9]+|0x[0-9a-f]*)"))) {
            require(labels.size == 4 && labels.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it })
        }
    }
    require(u.encodedPath == "/" || u.encodedPathSegments.all(addressSegment::matches))
    val canonical = u.toString().removeSuffix("/")
    val authority = value.substringAfter("://").substringBefore("/")
    require(value == canonical.replaceFirst("://${authority.lowercase()}", "://$authority"))
    return canonical
}

class SyncJoin private constructor(val address: String, internal val code: String) {
    companion object {
        fun parse(text: String, address: String? = null): SyncJoin {
            val input = text.trim()
            require(input.length <= 4096)
            val (url, code) = when {
                input.startsWith("SILOSCANA ") -> {
                    val parts = input.split(" ")
                    require(parts.size == 3 && parts[1].length == 64 && parts[2].length in 2..256)
                    fun decode(value: String): ByteArray {
                        require(value.length % 2 == 0 && value.all { it in 'A'..'P' })
                        return ByteArray(value.length / 2) { ((value[it * 2] - 'A') * 16 + (value[it * 2 + 1] - 'A')).toByte() }
                    }
                    decode(parts[2]).decodeToString(throwOnInvalidSequence = true) to decode(parts[1]).b64()
                }
                input.startsWith("https://siloserver.org/join#v1.") || input.startsWith("silo://join#v1.") -> {
                    val parts = input.substringAfter("#v1.").split(".")
                    require(parts.size == 2)
                    parts[0].raw().decodeToString(throwOnInvalidSequence = true) to parts[1]
                }
                else -> requireNotNull(address).trim().removeSuffix("/") to input
            }
            code.raw(32)
            return SyncJoin(serverAddress(url), code)
        }
    }
}

internal class SyncProblem(val status: Int, val problem: String?, val retrySeconds: Long?) : IOException()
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
            throw SyncProblem(code, problem, response.header("Retry-After")?.toLongOrNull())
        }
        val pin = response.handshake?.peerCertificates?.firstOrNull()?.publicKey?.encoded?.hash()?.b64()
        return SyncResponse(if (bytes.isEmpty()) emptyBody else bytes.json(), code, response.header("ETag"), pin)
    }
}
