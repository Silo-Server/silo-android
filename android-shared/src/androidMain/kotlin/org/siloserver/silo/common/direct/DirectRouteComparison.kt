package org.siloserver.silo.common.direct

import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.common.settings.AccountDeviceSettings
import org.siloserver.silo.network.SiloJson

/**
 * What one speed test measured on the regular path and then on the direct
 * one, over one network. A start takes the direct path unless this says it is
 * slow there and the regular one is much faster.
 */
@Serializable
data class DirectRouteComparison(
    val regularKbps: Int,
    val directKbps: Int,
    /** The direct path is at least this fast: its test never saw it settle. */
    val directIsLowerBound: Boolean,
    val measuredAtEpochMs: Long,
) {
    val prefersRegular: Boolean
        get() = !directIsLowerBound && directKbps < DIRECT_FAST_ENOUGH_KBPS && regularKbps >= directKbps * REGULAR_MARGIN

    /** One from the future, left by a clock set back, is not current: it would stand for as long as the clock is behind. */
    fun isCurrent(nowEpochMs: Long): Boolean {
        val lifetimeMs = if (prefersRegular) REGULAR_LIFETIME_MS else DIRECT_LIFETIME_MS
        return nowEpochMs - measuredAtEpochMs in 0 until lifetimeMs
    }

    companion object {
        /** A direct path this fast is always taken: it carries any video, so a faster regular one would show the viewer nothing. */
        const val DIRECT_FAST_ENOUGH_KBPS = 100_000

        /** How many times as fast as a slower direct path the regular one has to be before a start takes it instead. */
        const val REGULAR_MARGIN = 2

        /** How long a comparison that chose the direct path stands. */
        const val DIRECT_LIFETIME_MS = 7 * 24 * 60 * 60 * 1000L

        /** How long one that chose the regular path stands: shorter, so a network that was slow for a while goes back to Direct. */
        const val REGULAR_LIFETIME_MS = 24 * 60 * 60 * 1000L
    }
}

/**
 * Which network a [DirectRouteComparison] is kept for. It stays the same when
 * the device reconnects, which the speed test's own key
 * ([org.siloserver.silo.common.player.probe.probeNetworkKey]) does not: that
 * one tells whether the connection changed under a test. The Local route is
 * left out, as nothing is compared over it.
 */
internal fun comparisonNetworkKey(snapshot: PlaybackNetworkSnapshot): String = with(snapshot) {
    "$transport|$cellular|$metered|$vpn|${linkKey ?: "connection $networkId"}"
}

/**
 * The last [DirectRouteComparison] of each network ([comparisonNetworkKey]),
 * per saved account, on this device. The values are the account's device
 * settings, so they go when the account is removed.
 */
class DirectRouteComparisonStore(
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    prefs: () -> SharedPreferences,
) {
    private val prefs by lazy(prefs)

    /** The comparison of [network] for saved account [accountId] that stands now, if any. */
    fun current(accountId: String, network: String): DirectRouteComparison? =
        all(accountId)[network]?.takeIf { it.isCurrent(nowEpochMs()) }

    @Synchronized
    fun record(accountId: String, network: String, comparison: DirectRouteComparison) {
        val now = nowEpochMs()
        val kept = (all(accountId).filterValues { it.isCurrent(now) } + (network to comparison)).entries
            .sortedByDescending { it.value.measuredAtEpochMs }
            .take(NETWORK_LIMIT)
            .associate { it.toPair() }
        prefs.edit().putString(key(accountId), SiloJson.encodeToString(kept)).apply()
    }

    private fun all(accountId: String): Map<String, DirectRouteComparison> =
        prefs.getString(key(accountId), null)
            ?.let { runCatching { SiloJson.decodeFromString<Map<String, DirectRouteComparison>>(it) }.getOrNull() }
            .orEmpty()

    companion object {
        /** The networks remembered for one account; the oldest goes first. */
        const val NETWORK_LIMIT = 16

        internal fun key(accountId: String) = AccountDeviceSettings.key(accountId, "direct.route_comparisons")
    }
}
