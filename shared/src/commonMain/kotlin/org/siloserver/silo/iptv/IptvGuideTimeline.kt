package org.siloserver.silo.iptv

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure date, XMLTV timestamp, and EPG timeline math shared by TV and Phone.
 */
object IptvGuideTimeline {
    const val HALF_HOUR_MS = 30L * 60L * 1000L
    const val DAY_MS = 24L * 60L * 60L * 1000L

    /**
     * Parses XMLTV timestamp strings such as:
     * - `20261226073000 +0000`
     * - `20261226073000 -0500`
     * - `20261226073000` (defaults to UTC)
     * - `202612260730 +0100` (12-digit without seconds)
     */
    fun parseXmltvTimestamp(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim()
        // Extract leading digits (YYYYMMDDHHmm[ss])
        var digitEnd = 0
        while (digitEnd < s.length && s[digitEnd].isDigit()) digitEnd++
        if (digitEnd < 12) return null

        val year = s.substring(0, 4).toIntOrNull() ?: return null
        val month = s.substring(4, 6).toIntOrNull() ?: return null
        val day = s.substring(6, 8).toIntOrNull() ?: return null
        val hour = s.substring(8, 10).toIntOrNull() ?: return null
        val minute = s.substring(10, 12).toIntOrNull() ?: return null
        val second = if (digitEnd >= 14) s.substring(12, 14).toIntOrNull() ?: 0 else 0

        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }

        // Optional timezone offset (`+HHMM` or `-HHMM`)
        val rest = s.substring(digitEnd).trim()
        var offsetMs = 0L
        if (rest.length >= 5 && (rest[0] == '+' || rest[0] == '-')) {
            val sign = if (rest[0] == '+') 1L else -1L
            val tzHours = rest.substring(1, 3).toIntOrNull()
            val tzMins = rest.substring(3, 5).toIntOrNull()
            if (tzHours != null && tzMins != null && tzHours <= 14 && tzMins < 60) {
                offsetMs = sign * (tzHours * 3600L + tzMins * 60L) * 1000L
            }
        }

        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }
        return cal.timeInMillis - offsetMs
    }

    /** Rounds [nowMs] down to the nearest 30-minute boundary (for the EPG time ruler). */
    fun floorToHalfHour(nowMs: Long): Long =
        (nowMs / HALF_HOUR_MS) * HALF_HOUR_MS

    /** Computes the EPG window `[startMs, endMs)` for a given [dayOffset] from [nowMs]. */
    fun windowForDay(nowMs: Long, dayOffset: Int, windowHours: Int = 8): Pair<Long, Long> {
        val startMs = if (dayOffset == 0) {
            floorToHalfHour(nowMs) - HALF_HOUR_MS
        } else {
            val cal = Calendar.getInstance().apply {
                timeInMillis = nowMs
                add(Calendar.DAY_OF_YEAR, dayOffset)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            cal.timeInMillis
        }
        val hours = if (dayOffset == 0) windowHours else 24
        return startMs to (startMs + hours * 60L * 60L * 1000L)
    }

    fun formatClockHm(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).apply { this.timeZone = timeZone }
        return fmt.format(Date(epochMs))
    }

    fun formatClockHms(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).apply { this.timeZone = timeZone }
        return fmt.format(Date(epochMs))
    }

    fun formatDayLabel(nowMs: Long, dayOffset: Int, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            add(Calendar.DAY_OF_YEAR, dayOffset)
        }
        val shortDate = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).apply { this.timeZone = timeZone }
            .format(cal.time)
        return when (dayOffset) {
            0 -> "Today · $shortDate"
            -1 -> "Yesterday · $shortDate"
            1 -> "Tomorrow · $shortDate"
            else -> shortDate
        }
    }

    fun formatDurationHuman(durationMs: Long): String {
        val totalMinutes = (durationMs / 60_000L).coerceAtLeast(0L)
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return when {
            hours > 0 && mins > 0 -> "${hours}h ${mins}m"
            hours > 0 -> "${hours}h"
            else -> "${mins}m"
        }
    }

    fun formatBehindLive(behindMs: Long): String {
        val totalSec = (behindMs / 1000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.US, "-%d:%02d behind live", mins, secs)
    }

    fun formatUptime(seconds: Long): String {
        val s = seconds.coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val rem = s % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, rem)
    }
}
