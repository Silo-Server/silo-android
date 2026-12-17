package org.siloserver.silo.common.direct

import android.util.Log
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okio.Buffer
import org.siloserver.direct.Reading
import org.siloserver.silo.common.player.DirectReplanOutcome
import org.siloserver.silo.common.player.DirectSessionControl
import org.siloserver.silo.common.player.isLoopbackMediaUrl
import org.siloserver.silo.common.player.resolveRoutedDataSourceUrl
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.isSameHttpOrigin

/**
 * The process's one handler of the actions that belong to an open plan
 * (contract v1 step 8): `replan`, `stop_direct_only`, `regular_sample` and
 * `reopen_plans`. It finds the session by the action's `plan_id` through the
 * route [playback] opened on the client that raised the action, and has
 * [sessions] act on it. An action for a plan this process does not play is
 * dismissed, never left waiting. Every answer goes to the action's own
 * client through the coordinator, so none reaches a newer client.
 *
 * An action's `reason` goes to the log only, never to the server.
 */
class SiloDirectPlanActions(
    private val playback: SiloDirectPlayback,
    private val sessions: DirectSessionControl,
    private val sampler: DirectRegularSampler,
    /** The `X-Silo-Device-Id` a regular media request carries. */
    private val deviceId: suspend () -> String?,
    private val coordinator: () -> SiloDirectCoordinator? = { SiloDirect.coordinator },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : DirectPlanActionHandler {

    override suspend fun handle(action: DirectPlanAction, from: DirectBinding) {
        // The client that raised it closed meanwhile: no answer can reach it, and
        // nothing is done for it.
        if (!from.isLive) return log("${action.type} ${action.id} skipped: its client is gone")
        when (action) {
            is DirectPlanAction.Replan -> replan(action, from)
            is DirectPlanAction.StopDirectOnly -> stop(action, from)
            is DirectPlanAction.RegularSample -> sample(action, from)
            is DirectPlanAction.ReopenPlans -> reopen(action, from)
        }
    }

    /** The route of [planId] that a session plays now, opened on [from]'s client; null for any other. */
    private fun playing(planId: String, from: DirectBinding): SiloDirectPlayback.Open? =
        playback.routeFor(planId, from)?.takeIf(sessions::isPlaying)

    private suspend fun dismiss(from: DirectBinding, action: DirectPlanAction, planId: String? = null, why: String) {
        log("${action.type} ${action.id} dismissed: $why")
        coordinator()?.dismissAction(from, action.id, planId)
    }

    private suspend fun replan(action: DirectPlanAction.Replan, from: DirectBinding) {
        val route = playing(action.planId, from) ?: return dismiss(from, action, why = "plan not playing")
        log("replan ${action.id} reason=${action.reason.wire} transport=${action.mediaTransport.wire} http11=${action.requireHttp11}")
        when (val outcome = sessions.replanForDirect(route, action.mediaTransport.wire, action.requireHttp11 || route.requireHttp11)) {
            // Opening the successor plan answered it.
            DirectReplanOutcome.OPENED -> log("replan ${action.id} answered by its successor's open")
            // One replan per session at a time; whatever failed, the action ends here, so nothing loops.
            else -> dismiss(from, action, why = outcome.name.lowercase())
        }
    }

    private suspend fun stop(action: DirectPlanAction.StopDirectOnly, from: DirectBinding) {
        log("stop_direct_only ${action.id} reason=${action.reason.wire}")
        val route = playing(action.planId, from) ?: return dismiss(from, action, why = "plan not playing")
        // Closing the route answers it.
        if (!sessions.stopForDirect(route)) dismiss(from, action, why = "not stopped")
    }

    private suspend fun reopen(action: DirectPlanAction.ReopenPlans, from: DirectBinding) {
        for (planId in action.planIds) {
            val route = playing(planId, from)
            // Opening it again answers its entry.
            if (route == null || !sessions.reopenForDirect(route)) {
                dismiss(from, action, planId, why = if (route == null) "plan not playing" else "not reopened")
            }
        }
    }

    /**
     * One regular `GET` of the plan's media URL, recorded as a reading, or
     * `SampleFailed`: never a made-up reading. A cancelled sample is failed
     * too, and the cancellation goes on.
     */
    private suspend fun sample(action: DirectPlanAction.RegularSample, from: DirectBinding) {
        val reading = try {
            playing(action.planId, from)?.let { route -> take(action, route) }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { coordinator()?.sampleFailed(from, action.sampleId) }
            throw e
        }
        val answered = if (reading == null) {
            coordinator()?.sampleFailed(from, action.sampleId)
        } else {
            coordinator()?.recordReading(from, reading)
        }
        log("regular_sample ${action.id} ${if (reading == null) "failed" else "recorded kbps=${reading.kbps}"} answered=$answered")
    }

    private suspend fun take(action: DirectPlanAction.RegularSample, route: SiloDirectPlayback.Open): Reading? {
        val serverUrl = route.identity.serverUrl
        val url = regularMediaUrl(route.planJson, serverUrl) ?: return null
        val bearer = playback.bearerFor(route.identity) ?: return null
        val device = deviceId()?.takeIf(String::isNotBlank) ?: return null
        val headers = streamHeaders(route.planJson) + buildMap {
            put("Authorization", "Bearer $bearer")
            route.identity.profileId?.takeIf(String::isNotBlank)?.let { put("X-Profile-Id", it) }
            route.identity.profileToken?.takeIf(String::isNotBlank)?.let { put("X-Profile-Token", it) }
            put("X-Silo-Device-Id", device)
        }
        val taken = sampler.sample(url, headers, action.maxBytes, action.maxMs, http11 = action.requireHttp11 || route.requireHttp11)
            ?: return null
        return Reading(
            transport = Reading.Transport.REGULAR,
            kbps = taken.bytes * 8 / taken.ms,
            bytes = taken.bytes,
            ms = taken.ms,
            startedUnixMs = taken.startedUnixMs,
            lanes = 1,
            source = Reading.Source.SAMPLE,
            protocol = taken.protocol,
            lowerBound = false,
            sampleId = action.sampleId,
        )
    }

    private companion object {
        const val TAG = "SiloDirect"
    }
}

/**
 * The media URL of the server's plan JSON [planJson] on the saved server URL
 * [serverUrl]: its `stream.url`, resolved against it. Null for one off that
 * origin or on loopback, which a regular sample never reads.
 */
internal fun regularMediaUrl(planJson: String, serverUrl: String): String? {
    val stream = streamOf(planJson) ?: return null
    val raw = (stream["url"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: return null
    val url = resolveRoutedDataSourceUrl(serverUrl, raw)
    if (isLoopbackMediaUrl(url) || !isSameHttpOrigin(serverUrl, url)) return null
    return url
}

/** The `stream.headers` the server's plan names for its stream, which a regular request of it sends. */
private fun streamHeaders(planJson: String): Map<String, String> {
    val headers = streamOf(planJson)?.get("headers") as? JsonObject ?: return emptyMap()
    return headers.mapNotNull { (name, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { name to it } }.toMap()
}

/** The `stream` object of the server's plan JSON [planJson], or null when it has none or is unreadable. */
private fun streamOf(planJson: String): JsonObject? =
    runCatching { SiloJson.parseToJsonElement(planJson).jsonObject["stream"] as? JsonObject }.getOrNull()

/**
 * Takes one regular sample: a single `GET` on one new connection of its
 * own, kept apart from the player's pool so it cannot disturb the playing
 * session, at most `maxBytes` and `maxMs`, HTTP/1.1 only when asked.
 */
open class DirectRegularSampler(
    private val base: OkHttpClient,
    private val nowUnixMs: () -> Long = System::currentTimeMillis,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    class Sample(val bytes: Long, val ms: Long, val startedUnixMs: Long, val protocol: Reading.HttpProtocol)

    /** The sample, or null when the `GET` failed or read nothing. */
    open suspend fun sample(url: String, headers: Map<String, String>, maxBytes: Long, maxMs: Long, http11: Boolean): Sample? {
        if (maxBytes <= 0 || maxMs <= 0) return null
        return withContext(Dispatchers.IO) {
            val client = base.newBuilder()
                // One connection, kept by nothing: the player's pool never sees it.
                .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .callTimeout(maxMs, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .apply { if (http11) protocols(listOf(Protocol.HTTP_1_1)) }
                .build()
            val request = Request.Builder().url(url).get()
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .header("Range", "bytes=0-${maxBytes - 1}")
                .header("Cache-Control", "no-store")
                .build()
            val call = client.newCall(request)
            val cancelling = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
            val startedUnixMs = nowUnixMs()
            val started = elapsedMs()
            try {
                call.execute().use { response ->
                    if (response.code != 200 && response.code != 206) return@withContext null
                    val source = response.body?.source() ?: return@withContext null
                    val buffer = Buffer()
                    var bytes = 0L
                    try {
                        while (bytes < maxBytes) {
                            val read = source.read(buffer, minOf(SEGMENT, maxBytes - bytes))
                            if (read == -1L) break
                            bytes += read
                            buffer.clear()
                        }
                    } catch (e: InterruptedIOException) {
                        // `maxMs` ran out mid-body: what arrived in it is the sample.
                        currentCoroutineContext().ensureActive()
                    }
                    if (bytes <= 0) return@withContext null
                    Sample(bytes, (elapsedMs() - started).coerceIn(1, maxMs), startedUnixMs, response.protocol.toReadingProtocol())
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                null
            } finally {
                cancelling.dispose()
            }
        }
    }

    private fun Protocol.toReadingProtocol(): Reading.HttpProtocol = when (this) {
        Protocol.HTTP_2, Protocol.H2_PRIOR_KNOWLEDGE -> Reading.HttpProtocol.H2
        Protocol.QUIC -> Reading.HttpProtocol.H3
        else -> Reading.HttpProtocol.H1
    }

    private companion object {
        const val SEGMENT = 64L * 1024
    }
}
