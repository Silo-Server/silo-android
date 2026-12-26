package org.siloserver.silo.common.player

import android.graphics.Rect
import android.graphics.Typeface
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.settings.SubtitlePlacement
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Kept free on either side of the lines, in percent of the player's width. */
private const val SIDE_MARGIN_PERCENT = 3f

/** Between two captions stacked in one block. */
private const val STACK_GAP_FRACTION = 0.015f

/** How small text may get so that a tall block still fits, tried from its own size down. */
private val STACK_TEXT_SCALES = listOf(1f, 0.9f, 0.8f, 0.7f, 0.6f)

/** A dragged line this close to the middle, in percent of the width, goes to the middle. */
private const val CENTRE_SNAP = 2

/** The top of a block [stackHeight] tall at [height] (0 lowest, 100 highest) between [top] and [bottom]. */
internal fun freeStackTop(height: Int, stackHeight: Float, top: Float, bottom: Float): Float {
    val travel = max(0f, bottom - top - stackHeight)
    return top + (1f - height / 100f) * travel
}

/** The reverse of [freeStackTop]. A block with no room to move is at the lowest height. */
internal fun freeStackHeight(stackTop: Float, stackHeight: Float, top: Float, bottom: Float): Int {
    val travel = bottom - top - stackHeight
    if (travel <= 0f) return SubtitlePlacement.Y_RANGE.first
    return ((1f - (stackTop - top) / travel) * 100f).roundToInt().coerceIn(SubtitlePlacement.Y_RANGE)
}

/** The widest a line may be when shifted by [x], as a fraction of the pane's width. */
internal fun freeLineWidth(x: Int, titleSafeFraction: Float): Float {
    val margin = max(SIDE_MARGIN_PERCENT, titleSafeFraction * 100f)
    return 2f * (50f - abs(x) - margin) / 100f
}

/**
 * What the player leaves for moved text, in pixels of the player view.
 * [controlsTop] and [controlsBottom] are the edges of controls on screen now:
 * text keeps clear of them while they show, wherever the viewer put it.
 */
internal data class FreeSubtitlePane(
    val left: Int,
    val right: Int,
    val top: Int,
    val bottom: Int,
    val controlsTop: Int = bottom,
    val controlsBottom: Int = top,
) {
    /** Where a block that belongs at [wantedTop] goes while controls are up. */
    fun clearOfControls(wantedTop: Float, stackHeight: Float): Float {
        val lifted = if (wantedTop + stackHeight > controlsTop && controlsTop < bottom) controlsTop - stackHeight else wantedTop
        val lowered = if (lifted < controlsBottom && controlsBottom + stackHeight <= controlsTop) controlsBottom.toFloat() else lifted
        return lowered.coerceAtMost(bottom - stackHeight).coerceAtLeast(top.toFloat())
    }
}

/** Text on screen while it is being moved, in pixels of the player view. */
data class SubtitleMoveLayout(
    val text: Rect,
    /** Where the same text sits when nothing is moved. */
    val usualPlace: Rect,
    /** The height the text is at, also when it was never moved. */
    val height: Int,
    /** What the text can move through. */
    val pane: Rect,
) {
    /**
     * Where dragging the text by ([dx], [dy]) pixels puts it, when the drag
     * began at this layout and [from]. [textHeight] is how tall the text is
     * now: moved sideways, it wraps into more or fewer lines.
     */
    fun dragged(from: SubtitlePlacement, dx: Float, dy: Float, textHeight: Int = text.height()): SubtitlePlacement {
        val wanted = (from.x ?: 0) + (dx / pane.width().coerceAtLeast(1) * 100f).roundToInt()
        val shifted = from.shiftedTo(if (abs(wanted) <= CENTRE_SNAP) 0 else wanted)
        val height = freeStackHeight(text.top + dy, textHeight.toFloat(), pane.top.toFloat(), pane.bottom.toFloat())
        return if (dy == 0f) shifted else shifted.atHeight(height)
    }
}

/** Cues laid out as one block, ready for a canvas that covers the player view. */
internal class FreeSubtitleStack(val cues: List<Cue>, val top: Float, val height: Float, val width: Float)

/**
 * Lays out the captions that follow the viewer's position as one block:
 * [primary] at the bottom in the order it already has, [secondary] above it
 * ([secondaryBelow]: under it, for a viewer whose captions used to sit at the
 * top). [secondarySlot] is the room, as a fraction of the height, the first
 * subtitle keeps so the second one doesn't move with each of its lines.
 */
@UnstableApi
internal class FreeSubtitleLayout(
    private val playerWidth: Int,
    private val playerHeight: Int,
    textSizePx: Float,
    typeface: Typeface?,
    private val pane: FreeSubtitlePane,
    private val titleSafeFraction: Float,
) {
    private val canvas = SubtitleCueCanvas(playerWidth, playerHeight, textSizePx, typeface)

    private class Line(val cue: Cue, val top: Float)

    private class Block(val lines: List<Line>, val height: Float, val width: Float)

    fun layOut(
        primary: List<Cue>,
        secondary: List<Cue>,
        secondaryBelow: Boolean,
        secondarySlot: Float,
        x: Int,
        topFor: (stackHeight: Float) -> Float,
    ): FreeSubtitleStack {
        val room = (pane.bottom - pane.top).toFloat()
        val blocks = STACK_TEXT_SCALES.asSequence().map { block(primary, secondary, secondaryBelow, secondarySlot * playerHeight, x, it) }
        val block = blocks.firstOrNull { it.height <= room } ?: blocks.last()
        // Taller than the pane even at the smallest size: its top is what shows.
        val top = topFor(block.height).coerceAtLeast(pane.top.toFloat())
        val cues = block.lines.map { line ->
            line.cue.buildUpon()
                .setLine((top + line.top) / playerHeight, Cue.LINE_TYPE_FRACTION)
                .setLineAnchor(Cue.ANCHOR_TYPE_START)
                .build()
        }
        return FreeSubtitleStack(cues, top, block.height, block.width)
    }

    private fun block(
        primary: List<Cue>,
        secondary: List<Cue>,
        secondaryBelow: Boolean,
        slot: Float,
        x: Int,
        scale: Float,
    ): Block {
        val paneWidth = (pane.right - pane.left).toFloat()
        val lineWidth = freeLineWidth(x, titleSafeFraction) * paneWidth
        val centre = (pane.left + paneWidth * (50 + x) / 100f) / playerWidth
        val gap = STACK_GAP_FRACTION * playerHeight
        var widest = 0f

        fun column(cues: List<Cue>): Pair<List<Line>, Float> {
            var next = 0f
            val lines = cues.map { cue ->
                val placed = cue.withTextScale(scale).buildUpon()
                    .setPosition(centre)
                    .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
                    .setSize(lineWidth / playerWidth)
                    .build()
                val size = canvas.sizeOf(placed)
                widest = max(widest, size.width.toFloat())
                Line(placed, next).also { next += size.height + gap }
            }
            return lines to max(0f, next - gap)
        }

        val (firstLines, firstHeight) = column(primary)
        val (secondLines, secondHeight) = column(secondary)
        if (secondary.isEmpty()) return Block(firstLines, firstHeight, widest)
        val reserved = max(slot, if (primary.isEmpty()) 0f else firstHeight + gap)
        val height = reserved + secondHeight
        val (firstTop, secondTop) = if (secondaryBelow) 0f to reserved else height - firstHeight to 0f
        val lines = firstLines.map { Line(it.cue, it.top + firstTop) } + secondLines.map { Line(it.cue, it.top + secondTop) }
        return Block(lines, height, widest)
    }
}

/**
 * Whether [cue] is text without a place of its own, so the viewer's position
 * applies to it. An author's line, side position, box or vertical text stays
 * where it was put, and so does a picture.
 */
@UnstableApi
internal fun followsFreePosition(cue: Cue): Boolean {
    if (cue.bitmap != null || cue.text.isNullOrBlank()) return false
    if (cue.verticalType != Cue.TYPE_UNSET) return false
    val defaultLine = cue.line == Cue.DIMEN_UNSET || (cue.lineType == Cue.LINE_TYPE_NUMBER && cue.line == -1f)
    val defaultLineAnchor = cue.lineAnchor == Cue.TYPE_UNSET || cue.lineAnchor == Cue.ANCHOR_TYPE_START
    val centred = cue.position == Cue.DIMEN_UNSET ||
        (cue.position == 0.5f && (cue.positionAnchor == Cue.TYPE_UNSET || cue.positionAnchor == Cue.ANCHOR_TYPE_MIDDLE))
    return defaultLine && defaultLineAnchor && centred && (cue.size == Cue.DIMEN_UNSET || cue.size == 1f)
}

/** Whether the selected subtitle is one its author places: pictures (PGS, DVB, VobSub) or styled ASS. */
@UnstableApi
internal fun Tracks.selectedSubtitleHasFixedPlace(): Boolean = groups
    .filter { it.type == C.TRACK_TYPE_TEXT }
    .any { group ->
        (0 until group.length).any { i ->
            group.isTrackSelected(i) && group.getTrackFormat(i).let { format ->
                // Cues parsed during extraction keep the original type here.
                (if (format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) format.codecs else format.sampleMimeType) in
                    FIXED_PLACE_MIME_TYPES
            }
        }
    }

private val FIXED_PLACE_MIME_TYPES = setOf(
    MimeTypes.TEXT_SSA,
    MimeTypes.APPLICATION_PGS,
    MimeTypes.APPLICATION_DVBSUBS,
    MimeTypes.APPLICATION_VOBSUB,
)
