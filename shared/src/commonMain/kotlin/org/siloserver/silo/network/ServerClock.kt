package org.siloserver.silo.network

import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.fromHttpToGmtDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * A moment on this device: [wallMs] by its clock, which people and networks
 * change, and [elapsedMs] since the device's boot number [boot], which nothing
 * changes. The last two are null where they are not known.
 */
data class DeviceMoment(val wallMs: Long, val elapsedMs: Long? = null, val boot: Int? = null)

fun interface DeviceClock {
    fun now(): DeviceMoment
}

/**
 * What the servers' clocks say, learned from the dates of their answers. A
 * moment of this device is put on a server's clock only to be sent there or to
 * be compared with a time from there. Two moments of this device never need it.
 */
class ServerClock(val device: DeviceClock) {
    /** What each server's clock said when this device booted, by server ID. */
    private val atBoot = MutableStateFlow<Map<String, Long>>(emptyMap())

    fun knows(serverId: String): Boolean = serverId in atBoot.value

    fun answered(serverId: String, response: HttpResponse) {
        val date = response.serverTimeMs() ?: return
        answered(serverId, date, tookMs = response.responseTime.timestamp - response.requestTime.timestamp)
    }

    /** The server dated its answer [dateMs], in whole seconds, some time in the [tookMs] that it took. */
    internal fun answered(serverId: String, dateMs: Long, tookMs: Long) {
        val elapsedMs = device.now().elapsedMs ?: return
        val earliest = dateMs - elapsedMs
        val latest = earliest + 1000 + tookMs.coerceAtLeast(0)
        // Every answer narrows it down. The earliest is safe to start from: it never puts a moment in the future.
        atBoot.update { it + (serverId to (it[serverId]?.coerceIn(earliest, latest) ?: earliest)) }
    }

    /**
     * [moment] by the clock of [serverId], never later than now. By this
     * device's own clock while nothing is known of the server's.
     */
    fun timeOf(moment: DeviceMoment, serverId: String): Long {
        val now = device.now()
        val atBoot = atBoot.value[serverId]
        if (atBoot == null || now.elapsedMs == null) return minOf(moment.wallMs, now.wallMs)
        val serverNow = atBoot + now.elapsedMs
        val sinceBoot = moment.elapsedMs?.takeIf { moment.boot != null && moment.boot == now.boot }
        // From before the last boot, only this device's clock can tell how long ago it was.
        return minOf(serverNow, if (sinceBoot != null) atBoot + sinceBoot else serverNow - (now.wallMs - moment.wallMs))
    }
}

/** When the server sent this answer, by its own clock and in whole seconds, or null when it doesn't say. */
internal fun HttpResponse.serverTimeMs(): Long? =
    headers[HttpHeaders.Date]?.let { runCatching { it.fromHttpToGmtDate().timestamp }.getOrNull() }
