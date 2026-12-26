package org.siloserver.silo.common.network

import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.siloserver.silo.network.ANONYMOUS_USER_AGENT
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.DefaultServerIdentityApi.Companion.IDENTITY_PATH

/**
 * Finds the HTTPS address a plain-HTTP server address redirects to
 * (silo-apple `OverlayNameResolver.secureOrigin`).
 *
 * A proxy that sends every plain request to HTTPS still answers reads, so
 * server setup succeeds there. Sign-in is a POST, which stops at the
 * redirect, so the HTTPS address is the one to save.
 *
 * The lookup carries no credentials. It accepts one redirect, to HTTPS on the
 * same host and path, whose target answers Silo's identity operation.
 */
class SecureOriginResolver(client: OkHttpClient = OkHttpClient()) {
    private val client = client.newBuilder()
        // Followed by hand, once its target has been checked.
        .followRedirects(false)
        .build()

    /** The HTTPS address to save instead of [serverUrl], or null to keep it. */
    suspend fun secureOrigin(serverUrl: String): String? {
        val typed = serverUrl.toHttpUrlOrNull()?.takeUnless { it.isHttps } ?: return null
        return withTimeoutOrNull(TIMEOUT_MS) {
            val identity = typed.newBuilder().encodedPath(typed.encodedPath.trimEnd('/') + IDENTITY_PATH).build()
            get(identity) { it.redirectTarget() }
                ?.takeIf { it.isHttps && it.host == typed.host && it.encodedPath == identity.encodedPath }
                ?.takeIf { target -> get(target) { it.namesServer() } == true }
                ?.let(::serverAddress)
        }
    }

    private fun Response.redirectTarget(): HttpUrl? =
        header("Location")?.takeIf { isRedirect }?.let(request.url::resolve)

    private fun Response.namesServer(): Boolean {
        val body = if (isSuccessful) SiloJson.parseToJsonElement(peekBody(MAX_BODY_BYTES).string()) else null
        val id = (body as? JsonObject)?.get("server_id") as? JsonPrimitive
        // A JSON null is a primitive too, with the content "null".
        return id != null && id.isString && id.content.isNotBlank()
    }

    /** [identity] without the operation's path, keeping a base path in front of it. */
    private fun serverAddress(identity: HttpUrl): String = AndroidServerRegistry.normalizeUrl(
        HttpUrl.Builder().scheme(identity.scheme).host(identity.host).port(identity.port)
            .encodedPath(identity.encodedPath.removeSuffix(IDENTITY_PATH).ifEmpty { "/" })
            .build().toString(),
    )

    /** What [read] makes of the answer at [url]; null when there is none, or it can't be read. */
    private suspend fun <T> get(url: HttpUrl, read: (Response) -> T?): T? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url).header("User-Agent", ANONYMOUS_USER_AGENT).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

            override fun onResponse(call: Call, response: Response) =
                continuation.resume(response.use { runCatching { read(it) }.getOrNull() })
        })
    }

    private companion object {
        /** Both requests together; the address has already answered once. */
        const val TIMEOUT_MS = 8_000L

        /** An identity answer is a few hundred bytes. */
        const val MAX_BODY_BYTES = 64L * 1024
    }
}
