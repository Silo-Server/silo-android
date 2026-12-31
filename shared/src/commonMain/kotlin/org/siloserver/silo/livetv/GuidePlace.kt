package org.siloserver.silo.livetv

/**
 * Where the viewer is in the guide's time. A null [timeMs] is Now: what each
 * channel has on, moving with the clock. A null [viewStartMs] is the half hour
 * that holds now. Anything else is an instant the viewer went to, and the
 * clock does not move it.
 */
data class GuidePlace(val timeMs: Long? = null, val viewStartMs: Long? = null) {
    fun timeAt(nowMs: Long): Long = timeMs ?: nowMs

    fun viewStartAt(nowMs: Long): Long = viewStartMs ?: guideNowViewStart(nowMs)
}

/** Where the view starts while the viewer is at Now. */
fun guideNowViewStart(nowMs: Long): Long = nowMs.floorDiv(GUIDE_STEP_MS) * GUIDE_STEP_MS

/** Where the last hours that can be read end; nothing is shown past it. */
private fun guideEnd(nowMs: Long): Long = clampGuideStart(Long.MAX_VALUE / 2, nowMs) + GUIDE_WINDOW_MS

/** Keeps a view of [viewMs] inside the time that can be read. */
fun clampGuideView(startMs: Long, viewMs: Long, nowMs: Long): Long {
    val earliest = guideNowViewStart(nowMs - GUIDE_PAST_LIMIT_MS)
    return startMs.coerceIn(earliest, maxOf(earliest, guideEnd(nowMs) - viewMs))
}

/**
 * The start of the hours to read for a view from [fromMs] to [toMs], given
 * the hours held from [heldStartMs]: those, while the view is well inside
 * them, else six hours with the view in their middle.
 */
fun guideHoursFor(fromMs: Long, toMs: Long, heldStartMs: Long, nowMs: Long): Long {
    val earliest = clampGuideStart(Long.MIN_VALUE / 2, nowMs)
    val latest = clampGuideStart(Long.MAX_VALUE / 2, nowMs)
    val startsInside = fromMs - GUIDE_STEP_MS >= heldStartMs || heldStartMs <= earliest
    val endsInside = toMs + GUIDE_STEP_MS <= heldStartMs + GUIDE_WINDOW_MS || heldStartMs >= latest
    if (startsInside && endsInside) return heldStartMs
    val middle = fromMs + (toMs - fromMs) / 2 - GUIDE_WINDOW_MS / 2
    return clampGuideStart(middle.floorDiv(GUIDE_STEP_MS) * GUIDE_STEP_MS, nowMs)
}

/**
 * How far from Now a guide that starts over begins its way back, at most: the hours read around
 * Now ([guideHoursFor]) hold all it passes.
 */
fun guideGlideLimit(viewMs: Long): Long = ((GUIDE_WINDOW_MS - viewMs) / 2 - GUIDE_STEP_MS).coerceAtLeast(0).coerceAtMost(viewMs)

/**
 * One press of Right ([direction] 1) or Left (-1) on a row of the guide, with
 * [viewMs] of time on screen. The answer is the program beside the one the
 * viewer is on, brought on screen. A program or an empty stretch longer than
 * the screen is crossed a part at a time. Time that has not been read is
 * crossed by the half hour, so a press never waits for the server.
 *
 * Null when Left has nowhere to go but the channel itself: from what is on now.
 */
fun GuidePlace.step(blocks: List<GuideBlock>, direction: Int, nowMs: Long, viewMs: Long): GuidePlace? {
    val at = timeAt(nowMs)
    val viewStart = viewStartAt(nowMs)
    val index = blocks.indexOfFirst { at >= it.startMs && at < it.endMs }
    val block = blocks.getOrNull(index)
    val onNow = timeMs == null || block != null && nowMs >= block.startMs && nowMs < block.endMs
    if (direction < 0 && onNow && viewStart <= nowMs) return null

    fun land(timeMs: Long, viewStartMs: Long): GuidePlace? {
        val view = clampGuideView(viewStartMs, viewMs, nowMs)
        val time = timeMs.coerceIn(guideNowViewStart(nowMs - GUIDE_PAST_LIMIT_MS), guideEnd(nowMs) - 1)
        return if (time == at && view == viewStart) (if (direction < 0) null else this) else GuidePlace(time, view)
    }

    val part = (viewMs * 3 / 4).floorDiv(GUIDE_STEP_MS).coerceAtLeast(1) * GUIDE_STEP_MS
    if (block != null && block.endMs - block.startMs > viewMs) {
        if (direction > 0 && block.endMs > viewStart + viewMs) {
            val view = minOf(viewStart + part, block.endMs + GUIDE_LEAD_MS - viewMs)
            return land(maxOf(view, at), view)
        }
        if (direction < 0 && block.startMs < viewStart) {
            val view = maxOf(viewStart - part, block.startMs - GUIDE_LEAD_MS)
            if (onNow && view <= nowMs) return GuidePlace()
            return land(maxOf(view, block.startMs), view)
        }
    }

    val next = when {
        block != null -> blocks.getOrNull(index + direction)
        else -> null
    }
    val (startMs, endMs) = when {
        next != null -> next.startMs to next.endMs
        block != null && direction > 0 -> block.endMs to block.endMs + GUIDE_STEP_MS
        block != null -> block.startMs - GUIDE_STEP_MS to block.startMs
        else -> (at.floorDiv(GUIDE_STEP_MS) + direction).let { it * GUIDE_STEP_MS to (it + 1) * GUIDE_STEP_MS }
    }
    // Now is a stop on the way, also where nothing has been read yet.
    if (nowMs in startMs until endMs) return GuidePlace()
    val view = when {
        startMs >= viewStart && endMs <= viewStart + viewMs -> viewStart
        // Longer than the screen: the side the viewer comes from.
        endMs - startMs > viewMs -> if (direction > 0) startMs - GUIDE_LEAD_MS else endMs + GUIDE_LEAD_MS - viewMs
        startMs < viewStart -> startMs - GUIDE_LEAD_MS
        else -> endMs + GUIDE_LEAD_MS - viewMs
    }
    // What is coming is entered at its start, what is over at its end.
    return land(if (startMs > nowMs) startMs else endMs - 1, view)
}

/** The time left free beside a program brought on screen, so its neighbor shows. */
private const val GUIDE_LEAD_MS = 5 * 60 * 1000L
