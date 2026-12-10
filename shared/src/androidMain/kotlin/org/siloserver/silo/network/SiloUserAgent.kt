package org.siloserver.silo.network

import android.os.Build
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.HttpHeaders
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.siloserver.silo.network.localroute.asRoutedFor

/**
 * The `User-Agent` every Silo HTTP client sends, for example
 * `Silo-Android/1.2.0 (build 14; release; Android 15; Google Pixel 8)`.
 *
 * Each app installs it in `Application.onCreate` before any request, from its
 * own `BuildConfig`, so the version is the one the About row shows. Clients
 * read it per request, so one built before [install] still picks it up.
 *
 * The server identifies the app by the `X-Silo-Client-*` headers, which ride
 * API requests only. This header also covers media, artwork and probe
 * requests, which carry none of those, so the activity log and API usage
 * stats name the app on every request.
 */
object SiloUserAgent {
    @Volatile
    private var installed: String? = null

    /** The full agent once [install] has run, [ANONYMOUS_USER_AGENT] before. */
    val value: String get() = installed ?: ANONYMOUS_USER_AGENT

    /**
     * @param product `Silo-Android` or `Silo-Android-TV`.
     * @param version the app's `BuildConfig.VERSION_NAME`.
     * @param build CI's build number, or null for an unstamped build.
     * @param channel `release`, `sideload` or `dev`.
     */
    fun install(product: String, version: String, build: String?, channel: String?) {
        installValue(format(
            product = product,
            version = version,
            build = build,
            channel = channel,
            androidRelease = Build.VERSION.RELEASE,
            device = listOfNotNull(Build.MANUFACTURER?.trim(), Build.MODEL?.trim())
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(" "),
        ))
    }

    internal fun installValue(agent: String) {
        installed = agent
    }

    internal fun format(
        product: String,
        version: String,
        build: String?,
        channel: String?,
        androidRelease: String?,
        device: String?,
    ): String {
        val comment = listOfNotNull(
            build?.let(::commentPart)?.let { "build $it" },
            channel?.let(::commentPart),
            androidRelease?.let(::commentPart)?.let { "Android $it" },
            device?.let(::commentPart),
        )
        val agent = "${token(product, ANONYMOUS_USER_AGENT)}/${token(version, "unknown")}"
        return if (comment.isEmpty()) agent else "$agent (${comment.joinToString("; ")})"
    }

    // OkHttp rejects header values outside printable ASCII, and some devices
    // report a non-ASCII model, so every part is reduced to what is legal.
    private fun token(raw: String, fallback: String): String =
        raw.replace(NOT_TOKEN, "").ifEmpty { fallback }

    private fun commentPart(raw: String): String? =
        raw.replace(NOT_COMMENT, " ").trim().replace(SPACE_RUN, " ").ifEmpty { null }

    private val NOT_TOKEN = Regex("[^A-Za-z0-9.+_-]")

    // Non-printable or non-ASCII, or a character that would end a comment part.
    private val NOT_COMMENT = Regex("""[^\x20-\x7E]|[();\\]""")
    private val SPACE_RUN = Regex(" {2,}")
}

/** Sends [SiloUserAgent] on Ktor requests that set no `User-Agent` of their own. */
internal val SiloUserAgentPlugin = createClientPlugin("SiloUserAgent") {
    onRequest { request, _ ->
        if (request.headers[HttpHeaders.UserAgent] == null) {
            request.headers[HttpHeaders.UserAgent] = SiloUserAgent.value
        }
    }
}

/** Sends [SiloUserAgent] on OkHttp requests that set no `User-Agent` of their own. */
internal object SiloUserAgentInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header(HttpHeaders.UserAgent) != null) return chain.proceed(request)
        return chain.proceed(request.newBuilder().header(HttpHeaders.UserAgent, SiloUserAgent.value).build())
    }
}

/**
 * Replaces the full agent with [ANONYMOUS_USER_AGENT] on a redirect to another
 * origin. It runs as a network interceptor, so it sees every hop. A hop to the
 * call's local route is the same server.
 */
internal object CrossOriginUserAgentInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val callUrl = chain.call().request().url
        val hopUrl = request.url.toString()
        val sameOrigin = isSameHttpOrigin(callUrl.toString(), hopUrl) ||
            isSameHttpOrigin(callUrl.asRoutedFor(request).toString(), hopUrl)
        if (sameOrigin) return chain.proceed(request)
        return chain.proceed(request.newBuilder().header(HttpHeaders.UserAgent, ANONYMOUS_USER_AGENT).build())
    }
}

/** Sends [SiloUserAgent] to the call's own origin and only the product name to any other a redirect reaches. */
fun OkHttpClient.Builder.siloUserAgent(): OkHttpClient.Builder =
    addInterceptor(SiloUserAgentInterceptor).addNetworkInterceptor(CrossOriginUserAgentInterceptor)
