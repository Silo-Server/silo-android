package org.siloserver.silo.common.player.probe

import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.siloserver.direct.Reading
import org.siloserver.silo.common.direct.DirectBinding
import org.siloserver.silo.common.direct.DirectProbeOpening
import org.siloserver.silo.common.direct.DirectProbeUrl
import org.siloserver.silo.common.direct.DirectRouteComparison
import org.siloserver.silo.common.direct.DirectSpeedComparison
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.ProbeHttpProtocol
import org.siloserver.silo.network.apiv2.probeConnectionReceipt
import org.siloserver.silo.network.apiv2.probeRetryAfterSeconds

/*
 * The Silo Direct side of the connection speed test (contract v1 step 10): a
 * **Test speed** whose account has a Direct client measures the direct
 * connection after the regular one, and so does an automatic test on a
 * network where nothing compared the two lately. What both measured is the
 * comparison later starts go by, and every finished test goes to the bundle
 * as a reading.
 */

/**
 * The `size` of a **Test speed**'s Direct leg. One tap stays under the account's probe limit
 * of 2,000,000,000 bytes per 10 minutes: the regular leg asks for at most
 * 1,000,000,000 (the accurate test, or the baseline's 200,000,000 and its
 * four 200,000,000-byte comparison downloads), and this leg for half that,
 * the contract's cap per leg. An automatic test (100,000,000 for each path it
 * measures) in the same 10 minutes still fits.
 */
const val DIRECT_LEG_BYTES = 500_000_000L

/**
 * How long each leg of a **Test speed** with a Direct leg reads at most, so
 * the two rates compare. The Direct leg can read less
 * ([DIRECT_PROBE_READ_WITHIN_MS]).
 */
const val DIRECT_LEG_MAX_MS = 8_000L

/**
 * How long after `openProbe` returns the Direct leg reads at most, whatever
 * its first byte took. The probe URL stops working 10 seconds after it opens
 * and the gateway then cuts a body in progress, so the leg stops a second
 * before that: it measures for [DIRECT_LEG_MAX_MS] or the whole windows left,
 * the smaller.
 */
const val DIRECT_PROBE_READ_WITHIN_MS = 9_000L

/** Silo Direct, as the speed test uses it. [None] without it. */
interface DirectSpeedTests {
    /** Whether a **Test speed** made as [scope] runs a Direct leg. Asks the bundle nothing. */
    suspend fun runsDirectLeg(scope: AuthScopeSnapshot): Boolean

    /** Whether Silo Direct runs and no comparison of the two paths stands for [scope]'s account on [network] ([org.siloserver.silo.common.direct.comparisonNetworkKey]). */
    fun lacksRouteComparison(scope: AuthScopeSnapshot, network: String): Boolean = false

    /** Whether an automatic test made as [scope] has a direct path to measure; when it [waits], one still coming up counts. Wakes no engine. */
    suspend fun hasDirectPath(scope: AuthScopeSnapshot, waits: Boolean): Boolean = false

    /** Keeps what a test made as [scope] measured on both paths over [network], for later starts. */
    fun recordRouteComparison(scope: AuthScopeSnapshot, network: String, comparison: DirectRouteComparison) = Unit

    /** Opens the Direct leg's probe of [sizeBytes] for a test made as [scope]. */
    suspend fun openProbe(scope: AuthScopeSnapshot, sizeBytes: Long): DirectProbeOpening

    /** Hands [reading], a finished regular test made as [scope], to the client of that identity when one exists. */
    suspend fun record(scope: AuthScopeSnapshot, reading: Reading)

    /**
     * Hands [reading], a finished Direct leg, to the client [binding] names, the one that opened its probe, while
     * it is served. False when that client is gone or would not take it.
     */
    suspend fun recordDirect(binding: DirectBinding, reading: Reading): Boolean

    /** The bundle's direct and regular readings, or null with no client. */
    fun comparison(): DirectSpeedComparison?

    /** What names the client whose readings [comparison] gives, the same for every profile of its account; null with no client. */
    fun clientKey(): String?

    companion object {
        val None: DirectSpeedTests = object : DirectSpeedTests {
            override suspend fun runsDirectLeg(scope: AuthScopeSnapshot) = false
            override suspend fun openProbe(scope: AuthScopeSnapshot, sizeBytes: Long) = DirectProbeOpening.NoLeg
            override suspend fun record(scope: AuthScopeSnapshot, reading: Reading) = Unit
            override suspend fun recordDirect(binding: DirectBinding, reading: Reading) = false
            override fun comparison(): DirectSpeedComparison? = null
            override fun clientKey(): String? = null
        }
    }
}

/** Downloads a Direct probe's one loopback URL and hands the answer to `read`. */
fun interface DirectProbeDownload {
    suspend fun download(
        probe: DirectProbeUrl,
        read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
    ): BandwidthProbeResult
}

/**
 * [DirectProbeDownload] on its own OkHttp client. The bundle's gateway sends
 * the account's authorization and the device ID itself, so this request
 * carries nothing of the app's: [base] must be a client with no interceptor
 * of the app's own. It goes only to the probe URL itself, cleartext on the
 * IPv4 loopback address the gateway serves, through no proxy: no redirect is
 * followed and any other URL is refused before a byte leaves. Errors name no URL.
 */
class LoopbackProbeDownload(private val base: OkHttpClient) : DirectProbeDownload {
    override suspend fun download(
        probe: DirectProbeUrl,
        read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
    ): BandwidthProbeResult {
        if (!isGatewayProbeUrl(probe.url)) return read(BandwidthProbeResponseV2.Unavailable(0))
        val client = clientFor(probe.url)
        val request = Request.Builder().url(probe.url).get()
            .header("Accept", "application/octet-stream")
            .header("Cache-Control", "no-store")
            .build()
        val call = client.newCall(request)
        val cancelling = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            val response = try {
                withContext(Dispatchers.IO) { call.execute() }
            } catch (e: IOException) {
                throw ProbeDownloadFailed()
            }
            return response.use { answer(it, read) }
        } finally {
            cancelling.dispose()
        }
    }

    internal fun clientFor(url: String): OkHttpClient = base.newBuilder()
        .apply { interceptors().clear(); networkInterceptors().clear() }
        // The URL carries a token: a system or Wi-Fi proxy that does not exclude loopback must never see it.
        .proxy(Proxy.NO_PROXY)
        .addNetworkInterceptor(OnlyUrl(url))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private suspend fun answer(
        response: Response,
        read: suspend (BandwidthProbeResponseV2) -> BandwidthProbeResult,
    ): BandwidthProbeResult =
        when (response.code) {
            200 -> {
                val body = response.body?.byteStream() ?: return read(BandwidthProbeResponseV2.Unavailable(200))
                read(
                    BandwidthProbeResponseV2.Body(
                        connectionReceipt = probeConnectionReceipt(response.header(CONNECTION_RECEIPT)),
                        protocol = response.protocol.probeProtocol(),
                    ) { buffer ->
                        try {
                            runInterruptible(Dispatchers.IO) { body.read(buffer) }
                        } catch (e: IOException) {
                            throw ProbeDownloadFailed()
                        }
                    },
                )
            }
            429 -> read(BandwidthProbeResponseV2.RateLimited(probeRetryAfterSeconds(response.header("Retry-After"))))
            else -> read(BandwidthProbeResponseV2.Unavailable(response.code))
        }

    /** Lets only [url] out: a request for anything else on loopback, a redirect included, fails here. */
    private class OnlyUrl(private val url: String) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            if (chain.request().url.toString() != url) throw ProbeDownloadFailed()
            return chain.proceed(chain.request())
        }
    }

    private companion object {
        const val CONNECTION_RECEIPT = "Silo-Connection-Receipt"

        fun Protocol.probeProtocol(): ProbeHttpProtocol? = when (this) {
            Protocol.HTTP_1_0, Protocol.HTTP_1_1 -> ProbeHttpProtocol.H1
            Protocol.HTTP_2, Protocol.H2_PRIOR_KNOWLEDGE -> ProbeHttpProtocol.H2
            Protocol.QUIC -> ProbeHttpProtocol.H3
            else -> null
        }
    }
}

/** A Direct probe download failed. It carries no message: OkHttp's can name the URL, which holds a token. */
class ProbeDownloadFailed : IOException()

/** Whether [url] is a gateway probe URL: plain HTTP on 127.0.0.1 with a port, as the bundle serves it. */
internal fun isGatewayProbeUrl(url: String): Boolean {
    val parsed = url.toHttpUrlOrNull() ?: return false
    return parsed.scheme == "http" && parsed.host == "127.0.0.1" && parsed.port != 80
}

/** [this] as a bundle protocol. */
internal fun ProbeHttpProtocol.toReadingProtocol(): Reading.HttpProtocol = when (this) {
    ProbeHttpProtocol.H1 -> Reading.HttpProtocol.H1
    ProbeHttpProtocol.H2 -> Reading.HttpProtocol.H2
    ProbeHttpProtocol.H3 -> Reading.HttpProtocol.H3
}
