package org.siloserver.silo.livetv

/** A frame of the `tv` events channel. */
data class TvFrame(
    val kind: Kind,
    /** `tv.guide_changed`, `tv.collections_changed` or `tv.session_ended`; null for a snapshot. */
    val event: String?,
    /** The receiving profile's lineup revision, or null when the server could not read it. */
    val lineupRevision: String?,
    /** The live session that ended, on `tv.session_ended` only. Such a frame says nothing about the lineup. */
    val sessionId: String? = null,
) {
    enum class Kind { Snapshot, Event }

    companion object {
        const val GUIDE_CHANGED = "tv.guide_changed"
        const val COLLECTIONS_CHANGED = "tv.collections_changed"
        const val SESSION_ENDED = "tv.session_ended"
    }
}

/** What a frame asks of the profile's cached Live TV state. */
data class TvFrameEffect(
    /** Read the channel list and the collections again. */
    val reloadLineup: Boolean = false,
    /** Drop guide pages and cursors and read the guides on screen again. */
    val reloadGuides: Boolean = false,
    /** Read the capability document again: the on/off switch arrives as `tv.guide_changed`. */
    val refreshCapability: Boolean = false,
    /**
     * Non-null when a tuned channel must hear of it. True when the channel
     * itself may be gone or changed (the lineup revision moved, or the socket
     * reconnected and events may have been missed); false for a schedule
     * rebuild, which leaves the slot on air as it is.
     */
    val tunedLineupChanged: Boolean? = null,
) {
    val isNothing: Boolean get() = !reloadLineup && !reloadGuides && !refreshCapability && tunedLineupChanged == null
}

/**
 * The lineup revision one profile's cached lists were read under, and what
 * each response and event means against it.
 *
 * - A revision other than the held one, or null, reloads channels and
 *   collections and the guides.
 * - `tv.guide_changed`, and a snapshot after a reconnect, reload the guides
 *   whatever the revision (a schedule change does not move it), read the
 *   capability again and tell a tuned channel.
 * - The first snapshot of a connection run changes nothing by itself: what it
 *   would reload was read moments ago.
 * - The event for this profile's own favorite or hide write is not a second
 *   change: the write already reloaded everything.
 */
class LineupSync(private val now: () -> Long) {
    private var known = false
    private var revision: String? = null
    private var ownEchoUntilMs = 0L
    private var sawSnapshot = false

    /**
     * Records the revision a list, guide or tune answer carried. True when it
     * differs from the held one, so the lists and guides must be read again.
     */
    fun note(answerRevision: String): Boolean {
        if (answerRevision.isEmpty()) return false
        if (known && revision == answerRevision) return false
        val changed = known
        known = true
        revision = answerRevision
        return changed
    }

    /** This profile just wrote a favorite or a hidden mark and reloaded; its echo event follows. */
    fun ownWriteReloaded() {
        ownEchoUntilMs = now() + OWN_WRITE_ECHO_MS
    }

    fun apply(frame: TvFrame): TvFrameEffect {
        val firstSnapshot = frame.kind == TvFrame.Kind.Snapshot && !sawSnapshot
        if (frame.kind == TvFrame.Kind.Snapshot) sawSnapshot = true
        val lineupChanged = if (frame.lineupRevision == null) {
            !firstSnapshot
        } else {
            known && frame.lineupRevision != revision
        }
        // Only `tv.collections_changed` is the echo of an own favorite or
        // hide write. A `tv.guide_changed` at the same revision can carry a
        // schedule rebuild the server folded into it, and is never dropped.
        val ownEcho = frame.kind == TvFrame.Kind.Event && frame.event == TvFrame.COLLECTIONS_CHANGED &&
            !lineupChanged && now() < ownEchoUntilMs
        if (ownEcho) return TvFrameEffect()
        if (frame.lineupRevision != null) {
            known = true
            revision = frame.lineupRevision
        }
        val reconnected = frame.kind == TvFrame.Kind.Snapshot && !firstSnapshot
        val scheduleMayHaveChanged = reconnected || frame.event == TvFrame.GUIDE_CHANGED
        return TvFrameEffect(
            reloadLineup = lineupChanged,
            reloadGuides = scheduleMayHaveChanged || lineupChanged,
            refreshCapability = scheduleMayHaveChanged,
            tunedLineupChanged = if (scheduleMayHaveChanged) lineupChanged || reconnected else null,
        )
    }

    private companion object {
        // The server tells the profile's connections about its own write 0.5
        // to 1.5 seconds later.
        const val OWN_WRITE_ECHO_MS = 3_000L
    }
}
