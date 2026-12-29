package org.siloserver.silo.common.player

import android.graphics.Rect
import android.graphics.Typeface
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import kotlin.math.ceil
import kotlin.math.abs
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Kept free on either side of the lines, in percent of the frame's width. */
private const val SIDE_MARGIN_PERCENT = 3f

/** A dragged line this close to the middle, in percent of the width, goes to the middle. */
private const val CENTRE_SNAP = 2

private const val FRAME_ASPECT_RATIO = 16f / 9f

/** The top of a block [stackHeight] tall at [height]: 0 is the lowest place in [paneHeight], 100 the highest. */
internal fun freeStackTop(height: Float, stackHeight: Float, paneHeight: Float): Float =
    (1f - height / 100f) * max(0f, paneHeight - stackHeight)

/**
 * Where a settings preview draws text moved to [height]. Its shape and text
 * size aren't the player's, so a preset is at [presetInPlayer] there and at
 * [presetInPreview] here. Heights below and above it are spread evenly, so a
 * first step starts from the preset and both edges stay edges.
 */
internal fun heightInPreview(height: Int, presetInPlayer: Int, presetInPreview: Float): Float = when {
    presetInPlayer !in 1..99 || presetInPreview <= 0f || presetInPreview >= 100f -> height.toFloat()
    height <= presetInPlayer -> height * presetInPreview / presetInPlayer
    else -> 100f - (100 - height) * (100 - presetInPreview) / (100 - presetInPlayer)
}

/**
 * Where [preset] puts the top of text [stackHeight] tall in a player
 * [playerHeight] tall. The captions' canvas starts at [canvasTop]: the
 * picture, without the [titleSafe] part of it at each edge.
 */
internal fun presetTop(
    preset: SubtitlePositionPreset,
    stackHeight: Float,
    playerHeight: Float,
    canvasTop: Float,
    canvasHeight: Float,
    titleSafe: Float,
): Float = when (preset) {
    SubtitlePositionPreset.Bottom -> playerHeight * (1f - SUBTITLE_BOTTOM_SCREEN_FRACTION) - stackHeight
    SubtitlePositionPreset.LowerThird ->
        canvasTop + canvasHeight * (1f - subtitleBottomPaddingFraction(preset, titleSafe)) - stackHeight
    SubtitlePositionPreset.Top -> canvasTop + canvasHeight * SUBTITLE_TOP_LINE_FRACTION
}

/**
 * The height [preset] has a line of [textSizePx] at in a player that fills a
 * screen [width] by [height], with a 16:9 film in it.
 */
@UnstableApi
internal fun presetHeightOnScreen(preset: SubtitlePositionPreset, width: Int, height: Int, textSizePx: Float, titleSafe: Float): Int {
    val line = SubtitleCueCanvas(width, height, textSizePx, typeface = null).lineHeight * height
    val picture = min(height.toFloat(), width / FRAME_ASPECT_RATIO)
    val top = presetTop(
        preset,
        line,
        height.toFloat(),
        canvasTop = (height - picture) / 2f + picture * titleSafe,
        canvasHeight = picture * (1f - 2f * titleSafe),
        titleSafe,
    )
    return FreeSubtitlePane.of(width.toFloat(), height.toFloat()).heightAt(top, line)
}

/** The widest a line may be when shifted by [x], as a fraction of the frame's width. */
internal fun freeLineWidth(x: Int): Float = 2f * (50f - abs(x) - SIDE_MARGIN_PERCENT) / 100f

/**
 * What moved text can use, in pixels of the player.
 *
 * Up and down that is all of the player's [height], also under a camera or in
 * a TV's edges: a viewer who moves the text decides how near the edge it gets.
 * Sideways it is [left] to [right]: the largest centred 16:9 rectangle in the
 * player, without what is outside [safeLeft] and [safeRight].
 *
 * [controlsTop] and [controlsBottom] are the edges of controls on screen now:
 * text keeps clear of them while they show, wherever the viewer put it.
 */
data class FreeSubtitlePane(
    val left: Float,
    val right: Float,
    val height: Float,
    val safeLeft: Float = left,
    val safeRight: Float = right,
    val controlsTop: Float = height,
    val controlsBottom: Float = 0f,
) {
    val width: Float get() = right - left

    /** Whether a block [stackHeight] tall can go up or down at all. */
    fun hasTravel(stackHeight: Float): Boolean = height > stackHeight

    /** The top of a block [stackHeight] tall at height [y]. */
    fun topAt(y: Int, stackHeight: Float): Float = freeStackTop(y.toFloat(), stackHeight, height)

    /**
     * The height of a block [stackHeight] tall whose top is at [stackTop]. The
     * reverse of [topAt], but below 0 or above 100 for one that sticks out.
     */
    fun heightAt(stackTop: Float, stackHeight: Float): Int =
        if (hasTravel(stackHeight)) ((1f - stackTop / (height - stackHeight)) * 100f).roundToInt() else 0

    /** Where a block that belongs at [wantedTop] goes while controls are up. */
    fun clearOfControls(wantedTop: Float, stackHeight: Float): Float {
        val lifted = if (wantedTop + stackHeight > controlsTop && controlsTop < height) controlsTop - stackHeight else wantedTop
        val lowered = if (lifted < controlsBottom && controlsBottom + stackHeight <= controlsTop) controlsBottom else lifted
        return lowered.coerceAtMost(height - stackHeight).coerceAtLeast(0f)
    }

    companion object {
        /** For a player [width] by [height] whose safe area starts the given distances inside its sides. */
        fun of(width: Float, height: Float, insetLeft: Float = 0f, insetRight: Float = 0f): FreeSubtitlePane {
            val frameWidth = min(width, height * FRAME_ASPECT_RATIO)
            val left = (width - frameWidth) / 2f
            return FreeSubtitlePane(
                left = max(left, insetLeft),
                right = min(left + frameWidth, width - insetRight),
                height = height,
                safeLeft = insetLeft,
                safeRight = width - insetRight,
            )
        }
    }
}

/**
 * How high the text is. [value] is below 0 or above 100 for a preset that
 * sticks out of the player. [canChange] is false for text that fills all there is.
 */
data class SubtitleHeight(val value: Int, val canChange: Boolean = true)

/** Text on screen while it is being moved, in pixels of the player. */
data class SubtitleMoveLayout(
    val text: Rect,
    /** Where the same text sits when nothing is moved. */
    val usualPlace: Rect,
    /** The height the text is at, or for text that was never moved, the height a move starts from; see [FreeSubtitlePane.heightAt]. */
    val height: Int,
    val pane: FreeSubtitlePane,
    /** The top [height] stands for. [text] can be elsewhere: it keeps clear of controls while they show. */
    val placedTop: Float = text.top.toFloat(),
    /** False for text that fills all there is, or would once it is moved: it keeps the height it has. */
    val canMoveUpAndDown: Boolean = pane.hasTravel(text.height().toFloat()),
) {
    /**
     * Where dragging the text by ([dx], [dy]) pixels puts it, when the drag
     * began at this layout and [from]. [textHeight] is how tall the text is
     * now: moved sideways, it wraps into more or fewer lines.
     */
    fun dragged(from: SubtitlePlacement, dx: Float, dy: Float, textHeight: Int = text.height()): SubtitlePlacement {
        val across = (dx / pane.width.coerceAtLeast(1f) * 100f).roundToInt()
        val wanted = (from.x ?: 0) + across
        // Only a sideways drag snaps, or one straight up would undo a small shift.
        val shifted = from.shiftedTo(if (across != 0 && abs(wanted) <= CENTRE_SNAP) 0 else wanted)
        if (dy == 0f || (!from.isMoved && !canMoveUpAndDown) || !pane.hasTravel(textHeight.toFloat())) return shifted
        return shifted.atHeight(pane.heightAt(placedTop + dy, textHeight.toFloat()))
    }
}

/** Cues laid out as one block, for a canvas as wide as the player view and [canvasHeight] tall. */
internal class FreeSubtitleStack(
    val cues: List<Cue>,
    val top: Float,
    val height: Float,
    val width: Float,
    /** The middle of the lines, in pixels from the left. */
    private val centre: Float,
    /** The player's height, or more when the block reaches below it. */
    val canvasHeight: Int,
) {
    val bounds: Rect
        get() = Rect(
            (centre - width / 2f).roundToInt(),
            top.roundToInt(),
            (centre + width / 2f).roundToInt(),
            (top + height).roundToInt(),
        )
}

/**
 * Lays out the captions that follow the viewer's position as one block:
 * [primary] at the bottom in the order it already has, [secondary] above it
 * ([secondaryBelow]: under it, for a viewer whose captions used to sit at the
 * top). The first subtitle keeps the room of [SECONDARY_SLOT_FRACTION] so the
 * second one doesn't move with each of its lines, as on the caption canvas,
 * so moving the two doesn't change the space between them. That canvas goes
 * from [canvasLeft] to [canvasRight] and is [captionHeight] tall.
 */
@UnstableApi
internal class FreeSubtitleLayout(
    private val playerWidth: Int,
    private val playerHeight: Int,
    textSizePx: Float,
    typeface: Typeface?,
    private val pane: FreeSubtitlePane,
    private val canvasLeft: Float,
    private val canvasRight: Float,
    private val captionHeight: Int,
) {
    private val canvas = SubtitleCueCanvas(playerWidth, playerHeight, textSizePx, typeface)

    private class Line(val cue: Cue, val top: Float)

    /** [primaryTop] is how far the first subtitle starts below the top of the block. */
    private class Block(val lines: List<Line>, val height: Float, val width: Float, val centre: Float, val primaryTop: Float)

    /** [x] is null for text that isn't moved: its lines are as wide as the caption canvas makes them. */
    fun layOut(
        primary: List<Cue>,
        secondary: List<Cue>,
        secondaryBelow: Boolean,
        x: Int?,
        topFor: (stackHeight: Float, primaryTop: Float) -> Float,
    ): FreeSubtitleStack {
        val block = block(primary, secondary, secondaryBelow, x)
        val top = topFor(block.height, block.primaryTop).coerceAtLeast(0f)
        val canvasHeight = max(playerHeight, ceil(top + block.height).toInt())
        val cues = block.lines.map { line ->
            line.cue.buildUpon()
                .setLine((top + line.top) / canvasHeight, Cue.LINE_TYPE_FRACTION)
                .setLineAnchor(Cue.ANCHOR_TYPE_START)
                .build()
        }
        return FreeSubtitleStack(cues, top, block.height, block.width, block.centre, canvasHeight)
    }

    private fun block(
        primary: List<Cue>,
        secondary: List<Cue>,
        secondaryBelow: Boolean,
        x: Int?,
    ): Block {
        val lineWidth = if (x == null) canvasRight - canvasLeft else freeLineWidth(x) * pane.width
        val centre = if (x == null) (canvasLeft + canvasRight) / 2f else pane.left + pane.width * (50 + x) / 100f
        val gap = SECONDARY_GAP_FRACTION * captionHeight
        var widest = 0f

        fun column(cues: List<Cue>): Pair<List<Line>, Float> {
            var next = 0f
            val lines = cues.map { cue ->
                val placed = canvas.hugged(
                    cue.buildUpon()
                        .setPosition(centre / playerWidth)
                        .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
                        .setSize(lineWidth / playerWidth)
                        .build(),
                )
                val size = canvas.sizeOf(placed)
                widest = max(widest, size.width.toFloat())
                Line(placed, next).also { next += size.height + gap }
            }
            return lines to max(0f, next - gap)
        }

        val (firstLines, firstHeight) = column(primary)
        val (secondLines, secondHeight) = column(secondary)
        if (secondary.isEmpty()) return Block(firstLines, firstHeight, widest, centre, primaryTop = 0f)
        val reserved = max(SECONDARY_SLOT_FRACTION * captionHeight, if (primary.isEmpty()) 0f else firstHeight + gap)
        val height = reserved + secondHeight
        val (firstTop, secondTop) = if (secondaryBelow) 0f to reserved else height - firstHeight to 0f
        val lines = firstLines.map { Line(it.cue, it.top + firstTop) } + secondLines.map { Line(it.cue, it.top + secondTop) }
        return Block(lines, height, widest, centre, firstTop)
    }
}

/**
 * Whether [cue] is text without a place of its own, so the viewer's position
 * applies to it. An author's line, side position, box or vertical text stays
 * where it was put, and so does a picture. [formatLine] is the line the
 * track's format gives text whose author chose none.
 */
@UnstableApi
internal fun followsFreePosition(cue: Cue, formatLine: Float? = null): Boolean {
    if (cue.bitmap != null || cue.text.isNullOrBlank()) return false
    if (cue.verticalType != Cue.TYPE_UNSET) return false
    val defaultLine = cue.line == Cue.DIMEN_UNSET || (cue.lineType == Cue.LINE_TYPE_NUMBER && cue.line == -1f) ||
        (cue.lineType == Cue.LINE_TYPE_FRACTION && cue.line == formatLine)
    val defaultLineAnchor = cue.lineAnchor == Cue.TYPE_UNSET || cue.lineAnchor == Cue.ANCHOR_TYPE_START
    val centred = cue.position == Cue.DIMEN_UNSET ||
        (cue.position == 0.5f && (cue.positionAnchor == Cue.TYPE_UNSET || cue.positionAnchor == Cue.ANCHOR_TYPE_MIDDLE))
    return defaultLine && defaultLineAnchor && centred && (cue.size == Cue.DIMEN_UNSET || cue.size == 1f)
}

/** Why the subtitle on screen can't be moved freely. */
enum class FixedSubtitlePlace {
    /** A picture (PGS, DVB, VobSub). Its preset still applies. */
    Image,

    /** Placed by its author (styled ASS, TV captions) or part of the video. */
    Authored,
}

/** Why the selected subtitle can't be moved freely, or null when it can. */
@UnstableApi
internal fun Tracks.selectedSubtitleFixedPlace(): FixedSubtitlePlace? = FIXED_PLACE_MIME_TYPES[selectedSubtitleMimeType()]

/** The line the selected subtitle's format gives text whose author chose none; null when it leaves the line out. */
@UnstableApi
internal fun Tracks.selectedSubtitleFormatLine(): Float? =
    TX3G_DEFAULT_LINE.takeIf { selectedSubtitleMimeType() == MimeTypes.APPLICATION_TX3G }

@UnstableApi
private fun Tracks.selectedSubtitleMimeType(): String? = groups
    .filter { it.type == C.TRACK_TYPE_TEXT }
    .firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat) }
    // Cues parsed during extraction keep the original type in the codecs.
    ?.let { if (it.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) it.codecs else it.sampleMimeType }

/** Where Media3's `Tx3gParser` puts the top of MP4 text (`mov_text`) when the file names no place. */
private const val TX3G_DEFAULT_LINE = 0.85f

private val FIXED_PLACE_MIME_TYPES = mapOf(
    MimeTypes.APPLICATION_PGS to FixedSubtitlePlace.Image,
    MimeTypes.APPLICATION_DVBSUBS to FixedSubtitlePlace.Image,
    MimeTypes.APPLICATION_VOBSUB to FixedSubtitlePlace.Image,
    MimeTypes.TEXT_SSA to FixedSubtitlePlace.Authored,
    // The decoders give every row of these its own line.
    MimeTypes.APPLICATION_CEA608 to FixedSubtitlePlace.Authored,
    MimeTypes.APPLICATION_CEA708 to FixedSubtitlePlace.Authored,
    MimeTypes.APPLICATION_MP4CEA608 to FixedSubtitlePlace.Authored,
)
