package org.siloserver.silo.common.remote

import kotlin.math.abs

/** A report further off than this says that playback moved. */
private const val JUMP_SECONDS = 0.05
/** Closer than this it is still the report from before. */
private const val SAME_SECONDS = 0.00001
/** Reports that agree have to be this far apart. A leader that still loads is further behind in every one. */
private const val APART_MS = 200L

/**
 * Where the leader plays, as a line: its position minus the server's clock, which stays the same for
 * as long as it plays on. Times are the server's, from the snapshots.
 *
 * One report never says whether a leader plays or stands still, and the server moves each one on as
 * if it played. So a leader counts as playing once two different reports agree, or when nothing new
 * came for a while. The Apple apps go by the same rule.
 */
internal class LeaderLine {
    var offset: Double? = null
        private set
    /** Where playback last moved to, and when. */
    private var reference = 0.0
    private var since = 0L
    private var latest = 0L
    private var confirmed = false
    private var promised = false

    val steady get() = offset != null && !promised && (confirmed || latest - since >= SILENCE_MS)

    /**
     * True when playback moved, so that the next report matters. [promised] is where the last command
     * was to take the leader. The server shows that until the leader says something, so it is no report.
     */
    fun add(offset: Double, atMs: Long, promised: Boolean = false): Boolean {
        val last = this.offset
        val different = last == null || abs(offset - last) > SAME_SECONDS
        val moved = last == null || abs(offset - reference) > JUMP_SECONDS || this.promised && different
        this.offset = offset
        this.promised = promised
        latest = atMs
        if (moved) {
            reference = offset
            since = atMs
            confirmed = false
        } else if (different && atMs - since >= APART_MS) {
            confirmed = true
        }
        return moved
    }

    fun reset() {
        offset = null
        promised = false
    }

    private companion object {
        const val SILENCE_MS = 1_000L
    }
}

/** Where this screen was at [uptimeMs], and [serverMs] when the server takes that time. */
internal data class Report(val position: Double, val uptimeMs: Long, val serverMs: Long?, val playing: Boolean) {
    fun offBy(other: Report): Double = when {
        playing != other.playing -> Double.MAX_VALUE
        !playing -> abs(position - other.position)
        else -> abs(position - other.position - (uptimeMs - other.uptimeMs) / 1_000.0)
    }
}

/**
 * What this screen tells the others about where it is.
 *
 * They take two different reports that agree for a leader that plays, and cannot see when each was
 * read. So a leader that still loads never sends two of them moments apart, and never goes quiet.
 */
internal class Reports {
    private var last: Report? = null
    /** Where it was at the last look. */
    private var seenAt = 0.0
    private var movedAt = 0L
    private var strays = 0

    /** What to send now. Moments after the last report, a screen that has not jumped since repeats that one. */
    fun next(report: Report): Report {
        strays = 0
        val before = last
        val moved = before == null || report.offBy(before) > JUMP_SECONDS
        if (before != null && before.playing && report.playing && before.serverMs != null && report.serverMs != null &&
            report.uptimeMs - before.uptimeMs < APART_MS && (!moved || report.position == before.position)
        ) return before
        if (moved && report.playing) movedAt = report.uptimeMs
        // One that says exactly the same looks like the old one to the others. A tenth of a millisecond tells them apart.
        val new = if (before != null && report.playing && report.offBy(before) < SAME_SECONDS) report.copy(position = report.position + 0.0001) else report
        last = new
        return new
    }

    /**
     * Whether the others need a new report. It takes two looks in a row to say that the last one is off
     * by more than [tolerance], because a single reading can be. After a jump a few more follow, so that
     * the others can tell whether this screen plays. [busy] while an earlier one is still on its way.
     */
    fun due(now: Report, tolerance: Double, busy: Boolean): Boolean {
        val before = last ?: return false
        val stood = seenAt == before.position
        seenAt = now.position
        // It loaded, and now it moves. That is news at once, and settles nothing for the others yet.
        if (now.playing && stood && now.position != before.position && now.offBy(before) > JUMP_SECONDS) return true
        strays = if (now.offBy(before) > tolerance) strays + 1 else 0
        if (now.uptimeMs - before.uptimeMs < if (busy) BUSY_MS else APART_MS) return false
        return strays > 1 || now.playing && now.uptimeMs - movedAt < CONFIRM_MS
    }

    private companion object {
        /** With a look every tenth of a second, two reports are never more than half a second apart. */
        const val BUSY_MS = 400L
        const val CONFIRM_MS = 700L
    }
}
