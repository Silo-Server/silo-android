package org.siloserver.silo.common.network

import java.io.IOException
import java.net.Socket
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
 * An overlay network's provider (such as Tailscale) does the same for the bare
 * machine name of a server: `http://silo` leads to
 * `https://silo.tailnet.example`, the only name its certificate covers.
 *
 * The lookup carries no credentials. It accepts one redirect, to HTTPS on the
 * same path, whose target answers Silo's identity operation. The target is on
 * the same host, or completes its name while every connection ran over the
 * overlay. A completed name off the overlay is refused: anyone on the network
 * who can answer for `silo` could otherwise send the app to `silo.<their
 * domain>`, with a valid certificate. A name nobody typed ([overlayServer])
 * isn't even asked there.
 */
class SecureOriginResolver(
    client: OkHttpClient = OkHttpClient(),
    /** Whether a request's connection runs over an overlay network's tunnel ([isOverlayConnection]). */
    private val overOverlay: (Socket) -> Boolean = { false },
) {
    private val client = client.newBuilder()
        // Followed by hand, once its target has been checked.
        .followRedirects(false)
        .addNetworkInterceptor { chain ->
            // Connected, and nothing sent yet.
            val hop = chain.request().tag(Hop::class.java)
            hop?.overlay = chain.connection()?.socket()?.let(overOverlay) == true
            if (hop?.mayAsk == false) throw IOException("not an overlay connection")
            chain.proceed(chain.request())
        }
        .build()

    /** A server found by its bare overlay name. */
    data class OverlayServer(val origin: String, val serverId: String)

    /** The HTTPS address to save instead of [serverUrl], or null to keep it. */
    suspend fun secureOrigin(serverUrl: String): String? =
        serverUrl.toHttpUrlOrNull()?.let { follow(it, TIMEOUT_MS, overlayOnly = false) }?.origin

    /**
     * The server that answers to the bare machine [name] on this device's
     * overlay network, if any. A machine that answers to it on any other
     * network is sent no request.
     */
    suspend fun overlayServer(name: String): OverlayServer? =
        "http://$name".toHttpUrlOrNull()?.let { follow(it, DISCOVERY_TIMEOUT_MS, overlayOnly = true) }
            ?.takeIf { it.origin.isExpansionOf(name) }

    private fun String.isExpansionOf(name: String) = toHttpUrlOrNull()?.host.orEmpty().startsWith("$name.")

    private suspend fun follow(typed: HttpUrl, timeoutMs: Long, overlayOnly: Boolean): OverlayServer? = withTimeoutOrNull(timeoutMs) {
        if (typed.isHttps) return@withTimeoutOrNull null
        val identity = typed.newBuilder().encodedPath(typed.encodedPath.trimEnd('/') + IDENTITY_PATH).build()
        val (target, redirectedOverOverlay) = get(identity, overlayOnly) { it.redirectTarget() } ?: return@withTimeoutOrNull null
        if (!target.isHttps || target.encodedPath != identity.encodedPath) return@withTimeoutOrNull null
        val sameHost = target.host == typed.host
        val completesName = '.' !in typed.host && target.host.startsWith("${typed.host}.") && redirectedOverOverlay
        if (!sameHost && !completesName) return@withTimeoutOrNull null
        val (serverId, answeredOverOverlay) = get(target, overlayOnly) { it.serverId() } ?: return@withTimeoutOrNull null
        if (sameHost || answeredOverOverlay) OverlayServer(serverAddress(target), serverId) else null
    }

    private fun Response.redirectTarget(): HttpUrl? =
        header("Location")?.takeIf { isRedirect }?.let(request.url::resolve)

    private fun Response.serverId(): String? {
        val body = if (isSuccessful) SiloJson.parseToJsonElement(peekBody(MAX_BODY_BYTES).string()) else null
        val id = (body as? JsonObject)?.get("server_id") as? JsonPrimitive
        // A JSON null is a primitive too, with the content "null".
        return id?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** [identity] without the operation's path, keeping a base path in front of it. */
    private fun serverAddress(identity: HttpUrl): String = AndroidServerRegistry.normalizeUrl(
        HttpUrl.Builder().scheme(identity.scheme).host(identity.host).port(identity.port)
            .encodedPath(identity.encodedPath.removeSuffix(IDENTITY_PATH).ifEmpty { "/" })
            .build().toString(),
    )

    /** Filled in by the client's network interceptor with how the request travelled. */
    private class Hop(private val overlayOnly: Boolean) {
        @Volatile var overlay = false
        val mayAsk get() = overlay || !overlayOnly
    }

    /**
     * What [read] makes of the answer at [url], and whether it came over the
     * overlay; null when there is no answer, or it can't be read.
     */
    private suspend fun <T : Any> get(
        url: HttpUrl,
        overlayOnly: Boolean,
        read: (Response) -> T?,
    ): Pair<T, Boolean>? = suspendCancellableCoroutine { continuation ->
        val hop = Hop(overlayOnly)
        val request = Request.Builder().url(url).header("User-Agent", ANONYMOUS_USER_AGENT).tag(Hop::class.java, hop).build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

            override fun onResponse(call: Call, response: Response) =
                continuation.resume(response.use { runCatching { read(it) }.getOrNull() }?.let { it to hop.overlay })
        })
    }

    private companion object {
        /** Both requests together; the address has already answered once. */
        const val TIMEOUT_MS = 8_000L

        /** Discovery runs while someone looks at the setup screen; a name nobody answers to must give up quickly. */
        const val DISCOVERY_TIMEOUT_MS = 4_000L

        /** An identity answer is a few hundred bytes. */
        const val MAX_BODY_BYTES = 64L * 1024
    }
}
