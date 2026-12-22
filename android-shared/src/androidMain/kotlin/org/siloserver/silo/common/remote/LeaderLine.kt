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
    private var doubtedSince: Long? = null

    val steady get() = offset != null && !promised && (confirmed || latest - since >= SILENCE_MS)
    /** How long nobody has known whether it plays. */
    val doubtMs get() = doubtedSince?.let { latest - it } ?: 0

    /**
     * True when playback moved, so that the next report matters. [promised] is where the last command
     * was to take the leader. The server shows that until the leader says something, so it is no report.
     */
    fun add(offset: Double, atMs: Long, promised: Boolean = false): Boolean {
        val last = this.offset
        val different = last == null || abs(offset - last) > SAME_SECONDS
        val moved = last == null || abs(offset - reference) > JUMP_SECONDS || this.promised && different
        // One that loads only falls further behind. A little ahead of its last report, it plays, and its clock is unsteady.
        val ahead = last != null && !this.promised && offset - reference in 0.0..UNSTEADY_SECONDS && atMs - since >= APART_MS
        this.offset = offset
        this.promised = promised
        latest = atMs
        if (moved) {
            confirmed = ahead
            reference = offset
            since = atMs
        } else if (different && atMs - since >= APART_MS) {
            confirmed = true
        }
        doubtedSince = if (steady) null else doubtedSince ?: atMs
        return moved
    }

    fun reset() {
        offset = null
        promised = false
        doubtedSince = null
    }

    private companion object {
        const val UNSTEADY_SECONDS = 0.2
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
    private var loaded = false
    /** Since when it owes one report after the other, and when it last did. */
    private var busySince = 0L
    private var owedAt = 0L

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

    /** A seek begins something new, however long the player has been loading. */
    fun restart() { owedAt = 0L }

    /**
     * Whether the others need a new report. It takes two looks in a row to say that the last one is off
     * by more than [tolerance], because a single reading can be. After a jump a few more follow, so that
     * the others can tell whether this screen plays. [busy] while an earlier one is still on its way.
     *
     * None of this may go on for ever. The usual poll is enough for whoever is still off after a few
     * seconds, or after a long time while the player [loads].
     */
    fun due(now: Report, tolerance: Double, busy: Boolean, loads: Boolean): Boolean {
        val before = last ?: return false
        // It loaded, and now it moves. That is news at once, and settles nothing for the others yet.
        val starts = now.playing && seenAt == before.position && now.position != before.position && now.offBy(before) > JUMP_SECONDS
        seenAt = now.position
        strays = if (now.offBy(before) > tolerance) strays + 1 else 0
        val owed = starts || strays > 1 || now.playing && now.uptimeMs - movedAt < CONFIRM_MS
        if (starts || loads != loaded || now.uptimeMs - owedAt > CALM_MS) busySince = now.uptimeMs
        loaded = loads
        if (owed) owedAt = now.uptimeMs
        if (!owed || now.uptimeMs - busySince > if (loads) LOADING_MS else BRISK_MS) return false
        return starts || now.uptimeMs - before.uptimeMs >= if (busy) BUSY_MS else APART_MS
    }

    private companion object {
        const val BRISK_MS = 5_000L
        /** A little longer than the others wait for a leader that loads. */
        const val LOADING_MS = 25_000L
        const val CALM_MS = 5_000L
        /** With a look every tenth of a second, two reports are never more than half a second apart. */
        const val BUSY_MS = 400L
        const val CONFIRM_MS = 700L
    }
}
