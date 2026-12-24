package org.siloserver.silo.common.player

import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * Media3's `SubtitlePainter` draws every text cue without a line at the same
 * bottom spot and never moves one cue out of another's way. These lock the
 * stacking that keeps two captions shown at once (a sign and the dialogue under
 * it) readable.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class SubtitleSimultaneousCueTest {

    /** A cue as Media3's SubRip parser builds one without an alignment tag. */
    private fun subripCue(text: CharSequence): Cue = Cue.Builder().setText(text).build()

    /** A pop-on CEA-608 row as Media3's Cea608Decoder builds one: the bottom row is line -2. */
    private fun cea608Row(text: CharSequence, line: Float): Cue = Cue.Builder()
        .setText(text)
        .setTextAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setLine(line, Cue.LINE_TYPE_NUMBER)
        .setPosition(0.5f)
        .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
        .build()

    private fun group(vararg cues: Cue) = CueGroup(cues.toList(), 1_000L)

    @Test
    fun aCaptionThatStaysKeepsItsLineWhileTheLinesBesideItChange() {
        // A name card shown across two lines of dialogue, as in the issue's episode.
        val stacker = SimultaneousTextCueStacker()
        val first = subripCue("leading to a significant drop")
        val card = subripCue("[Authorized Representative] [Plaintiff]")
        val second = subripCue("and causing tremendous distress.")

        assertEquals("leading to a significant drop", stacker.stack(group(first)).cues.single().text.toString())
        assertEquals(
            "[Authorized Representative] [Plaintiff]\nleading to a significant drop",
            stacker.stack(group(first, card)).cues.single().text.toString(),
        )
        // The first line ends and the next one starts: the card stays on top
        // and the new line takes the freed bottom line.
        assertEquals(
            "[Authorized Representative] [Plaintiff]\nand causing tremendous distress.",
            stacker.stack(group(card, second)).cues.single().text.toString(),
        )
    }

    @Test
    fun cea608RowsAreLeftWhereTheDecoderPutThem() {
        // A two-row pop-on caption: rows 14 and 15 come out of Media3 as -3 and -2.
        // Those are authored rows, not Media3's stacking numbers, and each row is
        // centred on its own.
        val input = group(cea608Row("I'm going", -3f), cea608Row("HOME.", -2f))
        assertSame(input, SimultaneousTextCueStacker().stack(input))
    }

    @Test
    fun aColourMeantForALighterBackgroundGivesWayToTheViewers() {
        // Silo draws no authored background, so black text from a white box would vanish on a black one.
        val text = SpannableString("black yellow").apply {
            fun over(from: Int, to: Int, span: Any) = setSpan(span, from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            over(0, 12, StyleSpan(Typeface.ITALIC))
            over(0, 5, ForegroundColorSpan(Color.BLACK))
            over(0, 3, BackgroundColorSpan(Color.WHITE))
            over(6, 12, ForegroundColorSpan(Color.YELLOW))
            over(6, 12, BackgroundColorSpan(Color.BLACK))
        }

        fun drawnOn(viewerBox: Int?) =
            keepAuthoredTextStyle(subripCue(text), brightness = 100, viewerBox = viewerBox).text as Spanned
        val drawn = drawnOn(null)

        fun coloursAt(i: Int, on: Spanned = drawn) = on.getSpans(i, i + 1, ForegroundColorSpan::class.java).map { it.foregroundColor }
        assertEquals(emptyList(), coloursAt(0))
        assertEquals(listOf(Color.BLACK), coloursAt(3))
        assertEquals(listOf(Color.YELLOW), coloursAt(6))
        // Without an authored background, black still vanishes on the viewer's own black box.
        assertEquals(emptyList(), coloursAt(3, drawnOn(Color.BLACK)))
        assertEquals(listOf(Color.YELLOW), coloursAt(6, drawnOn(Color.BLACK)))
        assertEquals(12, drawn.getSpanEnd(drawn.getSpans(0, 12, StyleSpan::class.java).single()))
    }
}
