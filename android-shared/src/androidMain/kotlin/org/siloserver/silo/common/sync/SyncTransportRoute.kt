package org.siloserver.silo.common.sync

import java.io.IOException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509TrustManager
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.CleartextOriginNotApprovedException
import org.siloserver.silo.network.requiresApproval

class SyncPinMismatch : IOException()

/** Every connection on this isolated client must show the very same leaf key, including retries. */
private class ServerKey(private val expected: String?) : X509TrustManager {
    @Volatile var seen: String? = null
        private set
    @Volatile var changed = false
        private set

    @Synchronized
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException()
        val key = leaf.publicKey.encoded.hash().b64()
        if (key != (expected ?: seen ?: key)) {
            changed = true
            throw CertificateException()
        }
        seen = key
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    fun client(host: String): SyncTransport {
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@ServerKey), null) }
        val client = SyncHttp(OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, this)
            .connectTimeout(5, TimeUnit.SECONDS)
            .hostnameVerifier { name, session ->
                name == host && session.peerCertificates.firstOrNull()?.publicKey?.encoded?.hash()?.b64() == (expected ?: seen)
            })
        return SyncTransport { request ->
            try {
                client.execute(request)
            } catch (failure: IOException) {
                if (changed) throw SyncPinMismatch()
                throw failure
            }
        }
    }
}

/** Keep the original origin in signatures even when the TCP port also serves pinned TLS. */
internal class SyncRoute(
    val base: String,
    val serverId: String,
    val reached: Boolean,
    val presented: String?,
    private val client: SyncTransport,
) : SyncTransport {
    val endpoint = if (presented == null) base else base.toHttpUrl().newBuilder().scheme("https").port(base.toHttpUrl().port)
        .build().toString().removeSuffix("/")
    val mayReplacePin get() = presented != null || (reached && base.startsWith("https://"))

    /** Saved credentials require a validated original address or the deployment's known key. */
    fun permitsCredential(saved: String?, pin: String?): Boolean =
        if (presented != null) presented == pin else base == saved && endpoint.startsWith("https://")

    fun pinSighting(server: JsonObject): JsonObject? {
        if (presented == null || presented != server.optional("tls_pin")) return null
        val row = server.rows("addresses").singleOrNull { it.str("url") == base } ?: return null
        if ("pinned" in row) return null
        return emptyBody.set("type", "connections").set("at", stamp()).set("server_id", serverId)
            .set("join", server.str("added_at")).set("from", base).set("old", presented).set("next", presented)
            .set("transport", "pin")
    }

    override suspend fun execute(request: Request): SyncResponse {
        val url = request.url.toString()
        require(url.startsWith("$base/api/v2/"))
        if (!endpoint.startsWith("https://") && (request.header("Authorization") != null ||
                request.header("X-Profile-Token") != null || url == "$base/api/v2/auth/refresh")) throw IOException()
        return client.execute(request.newBuilder().url(endpoint + url.removePrefix(base)).build())
    }
}

internal suspend fun SyncTransport.route(
    address: String,
    server: JsonObject?,
    reached: Boolean,
    key: Boolean,
    consent: CleartextOriginConsent?,
): SyncRoute {
    val base = serverAddress(address)
    val url = base.toHttpUrl()
    val row = server?.rows("addresses")?.singleOrNull { it.str("url") == base }
    val trusted = reached || row?.optional("source") == "reached"
    val saved = org.siloserver.silo.network.localroute.LocalRoutes.state.savedPin(url.host, url.port)
    val pin = server?.optional("tls_pin")?.also { it.raw(32) } ?: saved?.routePin()
    val identity = "$base/api/v2/system/identity"
    fun checked(response: SyncResponse, peer: String?, client: SyncTransport): SyncRoute {
        val id = response.body.str("server_id")
        require(id.isNotBlank() && (server == null || id == server.str("server_id")))
        return SyncRoute(base, id, trusted, peer, client)
    }
    if (url.isHttps) {
        try {
            val response = request(identity)
            if (response.peer != pin || pin == null) {
                if (!trusted && key) throw IOException()
                return checked(response, null, this)
            }
        } catch (e: IOException) {
            if (e !is SSLPeerUnverifiedException && e !is SSLHandshakeException) throw e
            if (pin == null && !trusted) throw e
        }
    }
    if (pin != null || url.isHttps) {
        val trust = ServerKey(pin)
        val client = trust.client(url.host)
        val secure = url.newBuilder().scheme("https").port(url.port).build().toString().removeSuffix("/")
        try {
            val response = client.request("$secure/api/v2/system/identity")
            return checked(response, requireNotNull(trust.seen), client)
        } catch (e: IOException) {
            if (url.isHttps || e is SyncPinMismatch || trust.seen != null || trust.changed) throw e
        }
    }
    if (!trusted || saved != null || row?.containsKey("pinned") == true) throw IOException()
    if (consent == null || consent.requiresApproval(base)) throw CleartextOriginNotApprovedException(base)
    return checked(execute(Request.Builder().url(identity).build()), null, this)
}

internal suspend fun SyncTransport.selectRoute(
    server: JsonObject,
    preferred: String?,
    key: Boolean,
    consent: CleartextOriginConsent?,
    credentials: Boolean = false,
): SyncRoute {
    var failure: Exception? = null
    val candidates = server.rows("addresses").sortedWith(compareByDescending<JsonObject> { it.str("url") == preferred }
        .thenByDescending { it.optional("source") == "reached" })
    for (row in candidates) {
        try {
            val candidate = route(row.str("url"), server, false, key, consent)
            if (!credentials || candidate.permitsCredential(preferred, server.optional("tls_pin"))) return candidate
            failure = IOException()
        } catch (e: SyncPinMismatch) {
            throw e
        } catch (e: CleartextOriginNotApprovedException) {
            failure = e
        } catch (e: IOException) {
            failure = e
        }
    }
    throw failure ?: IOException()
}

internal fun String.routePin(): String {
    val bytes = java.util.Base64.getDecoder().decode(this)
    require(bytes.size == 32 && java.util.Base64.getEncoder().encodeToString(bytes) == this)
    return bytes.b64()
}

/** Record the evidence for a rotation with the queued operation so a 412 cannot reapply it to another join. */
internal suspend fun SyncRoute.connections(server: JsonObject, bearer: String): JsonObject? {
    val current = server.optional("tls_pin") ?: return null
    if (!endpoint.startsWith("https://") || presented != null && presented != current) return null
    val body = request("$base/api/v2/system/connections", headers = mapOf("Authorization" to "Bearer $bearer")).body
    if (body.optional("state") != "available" || body["allowed"] == kotlinx.serialization.json.JsonPrimitive(false)) return null
    require(body.str("server_id") == serverId)
    val local = body.value("local_route")
    val next = local.optional("spki_sha256")?.routePin() ?: current
    if (next != current && !mayReplacePin) throw SyncPinMismatch()
    val rows = buildList {
        for (row in body.rows("endpoints")) {
            val kind = row.optional("kind")
            if (kind == "public" || kind == "provider" && row.optional("state") == "connected") add(row)
        }
        if ("url" in local) add(local.set("kind", "local"))
    }.mapNotNull { row ->
        val address = row.optional("url") ?: return@mapNotNull null
        val url = runCatching { serverAddress(address.removeSuffix("/")) }.getOrNull() ?: return@mapNotNull null
        emptyBody.set("url", url).set("kind", row.str("kind"))
    }.distinctBy { it.str("url") }
    return emptyBody.set("type", "connections").set("at", stamp()).set("server_id", serverId)
        .set("join", server.str("added_at")).set("from", base).set("old", current).set("next", next)
        .set("transport", if (presented == current) "pin" else if (base.startsWith("https://")) "validated" else "plain")
        .with("offers" to kotlinx.serialization.json.JsonArray(rows))
}
