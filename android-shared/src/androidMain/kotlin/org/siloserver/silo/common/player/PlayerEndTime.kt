package org.siloserver.silo.common.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.localizedResources
import java.text.DateFormat
import java.util.Date
import java.util.TimeZone

/**
 * The zone for each instant on the player clock, by its name in the
 * platform's zone database. Null (the default, and library playback) is the
 * device's zone. A Live TV channel sets the zone the profile picked for Live
 * TV, so "Ends" reads in the same zone as the guide the viewer came from.
 */
val LocalPlayerTimeZoneId = compositionLocalOf<((Long) -> String?)?> { null }

/** The zone named [zoneId], or null for none or a name this device does not know. */
internal fun playerTimeZone(zoneId: String?): TimeZone? =
    zoneId?.takeIf { it.isNotBlank() }
        ?.let { id -> runCatching { java.time.ZoneId.of(id) }.getOrNull() }
        ?.let(TimeZone::getTimeZone)

/**
 * "11:42 PM": when [remainingSec] of media finishes at [speed], or null if
 * nothing is left. Shown in the zone [zoneAt] names for that instant, else in
 * the one [timeFormat] came with.
 */
internal fun playerFinishTime(
    nowMillis: Long,
    remainingSec: Double,
    speed: Double,
    timeFormat: DateFormat,
    zoneAt: ((Long) -> String?)? = null,
): String? {
    if (!remainingSec.isFinite() || remainingSec <= 0.0) return null
    val rate = if (speed.isFinite() && speed > 0.0) speed else 1.0
    val end = nowMillis + (remainingSec / rate * 1000).toLong()
    val endZone = playerTimeZone(zoneAt?.invoke(end))
    val format = if (endZone == null) timeFormat else (timeFormat.clone() as DateFormat).apply { timeZone = endZone }
    return format.format(Date(end))
}

/**
 * "Ends 11:42 PM" in the formatting locale, with the device's 12/24-hour
 * setting. The clock ticks on its own because the position stands still while
 * paused, and a paused end time still has to move with the clock. The label
 * is derived from the clock and the latest position, so a scrub updates it in
 * the same frame, and the caller recomposes only when the text changes.
 */
@Composable
fun rememberPlayerEndTimeLabel(remainingSec: Double, speed: Double): String? {
    val context = LocalContext.current
    // Keyed on the configuration: the activity keeps its context across an
    // in-place language change.
    val configuration = LocalConfiguration.current
    val formatLocale = currentFormatLocale()
    val timeFormat = remember(context, configuration, formatLocale) {
        val localized = context.createConfigurationContext(
            android.content.res.Configuration(configuration).apply { setLocale(formatLocale) },
        )
        android.text.format.DateFormat.getTimeFormat(localized)
    }
    val zone = LocalPlayerTimeZoneId.current
    val resources = localizedResources()
    val remaining = rememberUpdatedState(remainingSec)
    val rate = rememberUpdatedState(speed)
    val now = produceState(System.currentTimeMillis()) {
        while (true) {
            delay(1_000)
            value = System.currentTimeMillis()
        }
    }
    val endTimeLabel by remember(timeFormat, resources, zone) {
        derivedStateOf {
            playerFinishTime(now.value, remaining.value, rate.value, timeFormat, zone)
                ?.let { resources.getString(R.string.player_scrubber_endsAt, it) }
        }
    }
    return endTimeLabel
}
