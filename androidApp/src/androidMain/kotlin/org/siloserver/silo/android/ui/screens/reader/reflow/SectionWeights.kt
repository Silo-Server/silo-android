package org.siloserver.silo.android.ui.screens.reader.reflow

/** Book-level progress estimate from per-section text lengths, so we never
 *  pre-render unseen sections. */
class SectionWeights(private val approxChars: List<Int>) {
    private val total = approxChars.sum().coerceAtLeast(1)
    private val cumulativeBefore = IntArray(approxChars.size).also {
        var acc = 0
        for (i in approxChars.indices) { it[i] = acc; acc += approxChars[i] }
    }
    fun bookProgression(sectionIndex: Int, pageProgression: Double): Double {
        if (approxChars.isEmpty()) return pageProgression.coerceIn(0.0, 1.0)
        val i = sectionIndex.coerceIn(0, approxChars.lastIndex)
        val before = cumulativeBefore[i].toDouble() / total
        val weight = approxChars[i].toDouble() / total
        // Fall back to raw page progression for zero-length sections.
        val span = if (weight <= 0.0 && approxChars.size == 1) 1.0 else weight
        return (before + span * pageProgression.coerceIn(0.0, 1.0)).coerceIn(0.0, 1.0)
    }

    /** The place at a share of the book: the way back from [bookProgression]. */
    fun locatorAt(bookProgression: Double): ReflowLocator {
        val share = bookProgression.coerceIn(0.0, 1.0)
        val chars = share * total
        val section = approxChars.indices.lastOrNull { approxChars[it] > 0 && cumulativeBefore[it] <= chars } ?: 0
        val length = approxChars.getOrElse(section) { 0 }
        val within = if (length > 0) (chars - cumulativeBefore[section]) / length else 0.0
        return ReflowLocator(section, within.coerceIn(0.0, 1.0), share)
    }
}
