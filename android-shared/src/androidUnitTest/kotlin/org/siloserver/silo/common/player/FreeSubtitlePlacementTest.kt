package org.siloserver.silo.common.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.common.R
import org.siloserver.silo.common.player.subtitle.ClockedCueTrack
import org.siloserver.silo.common.player.subtitle.ClockedCueTrack.TimedCue
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import java.lang.reflect.Proxy
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36]) // Older ones measure text of every size alike.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FreeSubtitlePlacementTest {
    private val pane = FreeSubtitlePane(left = 0f, top = 50f, right = 1600f, bottom = 950f)

    private fun text(value: String): Cue = Cue.Builder().setText(value).build()

    private fun lines(count: Int) = text(List(count) { "A line" }.joinToString("\n"))

    private fun layOut(primary: List<Cue>, secondary: List<Cue> = emptyList(), x: Int = 0, y: Int = 0, below: Boolean = false) =
        FreeSubtitleLayout(
            1600, 1000, textSizePx = 40f, typeface = null, pane = pane, canvasLeft = 0f, canvasRight = 1600f, captionHeight = 1000,
        ).layOut(primary, secondary, below, x = x) { height, _ -> pane.topAt(y, height) }

    private fun assertFrame(left: Float, top: Float, width: Float, height: Float, actual: FreeSubtitlePane) {
        assertEquals(listOf(left, top, width, height), listOf(actual.left, actual.top, actual.width, actual.bottom - actual.top).map { (it * 10).roundToInt() / 10f })
    }

    @Test
    fun `the frame is the largest centred 16 to 9 in the player`() {
        assertFrame(0f, 0f, 1920f, 1080f, FreeSubtitlePane.of(1920f, 1080f))
        assertFrame(617.8f, 0f, 2204.4f, 1240f, FreeSubtitlePane.of(3440f, 1240f))
        assertFrame(0f, 312.3f, 390f, 219.4f, FreeSubtitlePane.of(390f, 844f))
        assertFrame(0f, 96f, 1024f, 576f, FreeSubtitlePane.of(1024f, 768f))
    }

    @Test
    fun `the safe area cuts the frame on every side it reaches, and only there`() {
        // Sideways phone: the camera is in the bar beside the frame.
        assertFrame(617.8f, 0f, 2204.4f, 1240f, FreeSubtitlePane.of(3440f, 1240f, insetLeft = 120f))
        // A frame as wide as the player loses what the camera takes, on that side alone.
        assertFrame(120f, 0f, 1800f, 1080f, FreeSubtitlePane.of(1920f, 1080f, insetLeft = 120f))
        assertFrame(0f, 0f, 1800f, 1080f, FreeSubtitlePane.of(1920f, 1080f, insetRight = 120f))
        assertFrame(96f, 54f, 1728f, 972f, FreeSubtitlePane.of(1920f, 1080f, 96f, 54f, 96f, 54f))
    }

    @Test
    fun `text taller than the frame grows it both ways, up to the safe area`() {
        val upright = FreeSubtitlePane.of(390f, 844f, insetTop = 40f)
        val grown = upright.roomFor(300f)
        assertEquals(300f, grown.bottom - grown.top, 0.01f)
        assertEquals(422f, (grown.top + grown.bottom) / 2f, 0.01f)
        assertFalse(upright.hasTravel(300f))
        assertEquals(upright.topAt(0, 300f), upright.topAt(100, 300f))

        val all = upright.roomFor(2_000f)
        assertEquals(40f to 844f, all.top to all.bottom)
        assertTrue(upright.hasTravel(100f))
        assertEquals(upright, upright.roomFor(100f))
    }

    @Test
    fun `text that fills its room keeps the height it has when it is dragged`() {
        val pane = FreeSubtitlePane.of(390f, 844f)
        val start = SubtitleMoveLayout(Rect(45, 272, 345, 572), Rect(45, 272, 345, 572), height = 0, pane = pane)
        assertFalse(start.canMoveUpAndDown)
        assertEquals(SubtitlePlacement(x = 10, y = 30), start.dragged(SubtitlePlacement(y = 30), 39f, -200f))
    }

    @Test
    fun `height runs from the lowest to the highest place the block fits`() {
        for (height in listOf(100f, 400f)) {
            assertEquals(950f - height, freeStackTop(0, height, 50f, 950f))
            assertEquals(50f, freeStackTop(100, height, 50f, 950f))
            // And back, so starting to move changes nothing on screen.
            for (y in 0..100) assertEquals(y, pane.heightAt(pane.topAt(y, height), height))
        }
    }

    @Test
    fun `a block with no room left stays inside the pane`() {
        assertEquals(50f, freeStackTop(0, 1200f, 50f, 950f))
        assertEquals(0, pane.heightAt(50f, 1200f))

        val tall = layOut(listOf(lines(60)), y = 0)
        assertEquals(50f, tall.top)
        // Full size and cut off at the bottom, not squeezed or pushed up.
        assertEquals(tall.top, tall.cues.single().line * tall.canvasHeight, 0.5f)
        assertTrue(tall.canvasHeight >= tall.top + tall.height)
    }

    @Test
    fun `shifted text gets narrower lines, so it wraps instead of leaving the screen`() {
        val long = text("A line of dialogue that needs more than half of the picture")
        val centred = layOut(listOf(long))
        for (x in listOf(-20, 20)) {
            val shifted = layOut(listOf(long), x = x)
            val centre = 1600 * (50 + x) / 100f
            assertTrue(centre - shifted.width / 2 >= 0f && centre + shifted.width / 2 <= 1600f, "x=$x width=${shifted.width}")
            assertTrue(shifted.height > centred.height, "wraps at x=$x")
            assertEquals(950f, shifted.top + shifted.height, 0.5f)
        }
    }

    @Test
    fun `two subtitles move as one block and keep their order`() {
        fun order(below: Boolean): Boolean {
            val stack = layOut(listOf(text("first")), listOf(text("second")), y = 50, below = below)
            assertTrue(stack.top >= 50f && stack.top + stack.height <= 950f)
            fun line(value: String) = stack.cues.single { it.text.toString() == value }.line
            return line("second") > line("first")
        }
        assertFalse(order(below = false))
        assertTrue(order(below = true))
    }

    @Test
    fun `controls push text out of the way only while they show`() {
        val covered = pane.copy(controlsTop = 700f, controlsBottom = 200f)
        assertEquals(600f, covered.clearOfControls(850f, 100f))
        assertEquals(200f, covered.clearOfControls(50f, 100f))
        assertEquals(400f, covered.clearOfControls(400f, 100f))
        assertEquals(850f, pane.clearOfControls(850f, 100f))
    }

    @Test
    fun `dragging follows the finger and snaps to the middle`() {
        val start = SubtitleMoveLayout(Rect(700, 850, 900, 950), Rect(700, 850, 900, 950), height = 0, pane = pane)
        val from = SubtitlePlacement()

        assertEquals(SubtitlePlacement(x = 10, y = 50), start.dragged(from, 160f, -400f))
        assertNull(start.dragged(from, 32f, -400f).x)
        assertEquals(3, start.dragged(from, 48f, -400f).x)
        assertNull(start.dragged(from, 160f, 0f).y, "sideways only: the height stays unset")
        assertEquals(1, start.dragged(SubtitlePlacement(x = 1), 0f, -400f).x, "up only: a small shift stays")
        assertEquals(20 to 100, start.dragged(from, 5_000f, -5_000f).let { it.x to it.y })
    }

    @Test
    fun `only text without a place of its own can be moved`() {
        assertTrue(followsFreePosition(text("Hello")))
        assertFalse(followsFreePosition(text("Sign").buildUpon().setLine(0.2f, Cue.LINE_TYPE_FRACTION).build()))
        assertFalse(followsFreePosition(text("Row").buildUpon().setLine(-3f, Cue.LINE_TYPE_NUMBER).build()))
        assertFalse(followsFreePosition(text("Side").buildUpon().setPosition(0.1f).setPositionAnchor(Cue.ANCHOR_TYPE_START).build()))
        assertFalse(followsFreePosition(text("縦").buildUpon().setVerticalType(Cue.VERTICAL_TYPE_RL).build()))
        assertFalse(followsFreePosition(picture))
    }

    private fun mp4Text(value: String, line: Float = 0.85f) =
        text(value).buildUpon().setLine(line, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START).build()

    @Test
    fun `text in an MP4 can be moved unless the file places it`() {
        tracks = textTrack(MimeTypes.APPLICATION_TX3G)
        show(SubtitlePlacement(), mp4Text("Hello"))
        assertEquals(emptyList(), moved)
        assertEquals(0.85f, usual.single().line)

        manager.moveSample = "Sample"
        val start = assertNotNull(manager.moveLayout.value)
        assertEquals("Hello", usual.single().text.toString(), "the line on screen, not the sample")
        assertEquals(emptyList(), moved)
        assertEquals(900 * 0.85f, start.text.top.toFloat(), 1f, "starting to move leaves the text where it was")

        show(SubtitlePlacement(y = 100), mp4Text("Hello"))
        assertEquals(start.pane.top, manager.moveLayout.value!!.text.top.toFloat())
        show(SubtitlePlacement(y = 100), mp4Text("Sign", line = 0.3f))
        assertEquals(emptyList(), moved)
        assertEquals(0.3f, usual.single().line)

        // The same line in another format is its author's.
        tracks = textTrack(MimeTypes.TEXT_VTT)
        show(SubtitlePlacement(y = 100), mp4Text("Sign"))
        assertEquals(emptyList(), moved)
    }

    @Test
    fun `MP4 text starts its move where it was, also with a second subtitle or between lines`() {
        tracks = textTrack(MimeTypes.APPLICATION_TX3G)
        show(SubtitlePlacement(), mp4Text("Hello"))
        manager.moveSample = "Sample"
        fun topOf(text: String) = (usual + moved).single { it.text.toString() == text }.let { it.line * 900 }
        val alone = topOf("Hello")
        manager.secondaryTrack = ClockedCueTrack(listOf(TimedCue(0L, Long.MAX_VALUE, text("Zweite Zeile"))))
        show(SubtitlePlacement(), mp4Text("Hello"))
        assertEquals(alone, topOf("Hello"), 1f)
        assertEquals(manager.moveLayout.value!!.height, manager.heightOf(SubtitlePlacement(), view).value)

        manager.secondaryTrack = null
        show(SubtitlePlacement())
        assertEquals(alone, topOf("Sample"), 1f)
        assertEquals(manager.moveLayout.value!!.height, manager.heightOf(SubtitlePlacement(), view).value)
    }

    @Test
    fun `TV captions have a fixed place`() {
        for (type in listOf(MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_CEA708, MimeTypes.APPLICATION_MP4CEA608)) {
            tracks = textTrack(type)
            show(SubtitlePlacement(y = 40), text("Row").buildUpon().setLine(-3f, Cue.LINE_TYPE_NUMBER).build())
            assertEquals(FixedSubtitlePlace.Authored, manager.fixedPlace.value, type)
        }
    }

    // ---- In a player view ----------------------------------------------------

    private val picture = Cue.Builder()
        .setBitmap(Bitmap.createBitmap(200, 40, Bitmap.Config.ARGB_8888))
        .setPosition(0.4f).setLine(0.85f, Cue.LINE_TYPE_FRACTION).setSize(0.2f).setBitmapHeight(0.05f)
        .build()

    private val manager = SubtitleManager()
    private var cues: List<Cue> = emptyList()
    private var tracks: Tracks = textTrack(MimeTypes.APPLICATION_SUBRIP)
    private var videoSize = VideoSize.UNKNOWN
    private val listeners = mutableListOf<Player.Listener>()

    private fun textTrack(mimeType: String) = Tracks(
        listOf(Tracks.Group(TrackGroup(Format.Builder().setSampleMimeType(mimeType).build()), false, intArrayOf(4), booleanArrayOf(true))),
    )

    private val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { self, method, args ->
        when (method.name) {
            "getApplicationLooper" -> Looper.getMainLooper()
            "getCurrentTracks" -> tracks
            "getCurrentCues" -> CueGroup(cues, 0L)
            "getVideoSize" -> videoSize
            "getMediaMetadata" -> MediaMetadata.EMPTY
            "getCurrentTimeline" -> Timeline.EMPTY
            "getPlaybackState" -> Player.STATE_READY
            "isCommandAvailable" -> true
            "addListener" -> listeners.add(args[0] as Player.Listener).let { null }
            "hashCode" -> System.identityHashCode(self)
            "equals" -> self === args[0]
            else -> when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                Float::class.javaPrimitiveType -> 1f
                else -> null
            }
        }
    } as Player

    private var windowInsets: WindowInsets? = null

    private val view = object : PlayerView(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getRootWindowInsets(): WindowInsets? = windowInsets
    }.also {
        it.useController = false
        size(it, 1600, 900)
    }

    private fun size(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    private fun show(placement: SubtitlePlacement, vararg shown: Cue) {
        if (view.player == null) view.player = player
        cues = shown.toList()
        manager.placement = placement
        manager.applyAppearance(view, SubtitleAppearance(position = placement.position), 100)
        manager.syncSubtitleVideoBounds(view)
        listeners.toList().forEach {
            it.onTracksChanged(tracks)
            it.onCues(CueGroup(cues, 0L))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun drawn(layer: SubtitleView?): List<Cue> = layer?.let {
        SubtitleView::class.java.getDeclaredField("cues").apply { isAccessible = true }.get(it) as List<Cue>
    }.orEmpty()

    private val moved: List<Cue> get() = drawn(view.findViewById(R.id.free_subtitle_view))
    private val usual: List<Cue> get() = drawn(view.subtitleView)

    @Test
    fun `plain text is drawn where the viewer put it, an authored sign stays`() {
        val sign = text("SIGN").buildUpon().setLine(0.2f, Cue.LINE_TYPE_FRACTION).build()
        show(SubtitlePlacement(), text("Hello"), sign)
        assertEquals(emptyList(), moved, "nothing changes until the subtitles are moved")
        val before = usual.single { it.text.toString() == "SIGN" }

        show(SubtitlePlacement(SubtitlePositionPreset.Top, y = 100), text("Hello"), sign)
        assertEquals("Hello", moved.single().text.toString())
        assertTrue(moved.single().line < 0.1f)
        val after = usual.single()
        assertEquals("SIGN", after.text.toString())
        assertEquals(before.line, after.line)

        manager.freePositionEnabled = false
        assertEquals(emptyList(), moved, "picture in picture keeps the usual place")
        assertEquals(2, usual.size)
    }

    @Test
    fun `beside a line with a place of its own the second subtitle keeps clear, and no sample shows`() {
        val dialogue = text("Placed by its author").buildUpon().setLine(0.6f, Cue.LINE_TYPE_FRACTION).build()
        manager.secondaryTrack = ClockedCueTrack(listOf(TimedCue(0L, Long.MAX_VALUE, text("Zweite Zeile"))))
        show(SubtitlePlacement(), dialogue)
        val before = usual.map { it.text.toString() to it.line }
        manager.moveSample = "Sample"
        // Right on top of the dialogue.
        show(SubtitlePlacement(y = 40), dialogue)
        assertEquals(emptyList(), moved)
        assertEquals(before, usual.map { it.text.toString() to it.line })

        show(SubtitlePlacement(y = 40), text("Hello"))
        assertEquals(setOf("Hello", "Zweite Zeile"), moved.map { it.text.toString() }.toSet())
    }

    @Test
    fun `moved text on an upright phone keeps clear of the controls`() {
        videoSize = VideoSize(1920, 1080)
        show(SubtitlePlacement(y = 100), text("Hello"))
        view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame).setAspectRatio(16f / 9f)
        repeat(2) {
            size(view, 900, 1600)
            manager.syncSubtitleVideoBounds(view)
        }
        manager.moveSample = "Sample"
        val canvas = assertNotNull(view.subtitleView)
        // Neither bar reaches the picture in the middle, so nothing is lifted or covered there.
        fun controls(top: Int, bottom: Int) = manager.liftTextCues(canvas, 0, windowTopPx = top, windowBottomPx = bottom)

        val alone = manager.moveLayout.value!!.text.top
        controls(top = 700, bottom = 700)
        assertTrue(manager.moveLayout.value!!.text.top >= 700)
        show(SubtitlePlacement(y = 0), text("Hello"))
        assertTrue(manager.moveLayout.value!!.text.bottom <= 900)
        show(SubtitlePlacement(y = 100), text("Hello"))
        controls(top = 0, bottom = 0)
        assertEquals(alone, manager.moveLayout.value!!.text.top)
    }

    /** The columns the moved text's background covers on screen. */
    private fun boxColumns(): IntRange {
        val layer = assertNotNull(view.findViewById<SubtitleView>(R.id.free_subtitle_view))
        size(view, 1600, 900)
        val bitmap = Bitmap.createBitmap(1600, 900, Bitmap.Config.ARGB_8888)
        layer.draw(Canvas(bitmap))
        val row = manager.moveLayout.value!!.text.let { it.top + 2 }
        val filled = (0 until 1600).filter { Color.alpha(bitmap.getPixel(it, row)) > 0 }
        return filled.first()..filled.last()
    }

    @Test
    fun `the background is as wide as the text, wherever it was moved`() {
        val short = "Hello"
        val twoLines = "The first line is a good deal longer\nthan this"
        val wraps = "A line of dialogue that needs a good deal more room than the picture has when it is moved all the way to one side"
        manager.moveSample = "Sample"
        for (value in listOf(short, twoLines, wraps)) {
            for (x in listOf(-20, 0, 12)) {
                show(SubtitlePlacement(x = x.takeIf { it != 0 }, y = 40), text(value))
                val outline = manager.moveLayout.value!!.text
                val box = boxColumns()
                assertTrue(
                    // The painter pads the box a little more than the text, on both sides alike.
                    outline.left - box.first in 0..6 && box.last - outline.right in 0..6,
                    "x=$x box=$box text=$outline: ${value.take(20)}",
                )
                if (value == short) assertTrue(box.last - box.first < 400, "x=$x box=$box")
            }
        }
    }

    @Test
    fun `a menu starts from the height the text is drawn at, also in the bars around the picture`() {
        videoSize = VideoSize(1920, 1080)
        show(SubtitlePlacement(), text("Hello"))
        view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame).setAspectRatio(16f / 9f)
        size(view, 900, 1600)
        manager.syncSubtitleVideoBounds(view)
        size(view, 900, 1600)
        for (preset in SubtitlePositionPreset.entries) {
            manager.moveSample = null
            show(SubtitlePlacement(preset), text("Hello"))
            val inMenu = manager.heightOf(SubtitlePlacement(preset), view).value
            manager.moveSample = "Sample"
            assertEquals(manager.moveLayout.value!!.height, inMenu, "$preset")
        }
        // Bottom puts the text low on the screen, far below the picture in its middle.
        assertTrue(manager.heightOf(SubtitlePlacement(), view).value < 0)
        assertEquals(40, manager.heightOf(SubtitlePlacement(SubtitlePositionPreset.Top, y = 40), view).value)
    }

    @Test
    fun `the height a preset is said to have without a player is the one it has in it, also with a TV's edges`() {
        for (titleSafe in listOf(0f, 0.05f)) {
            manager.titleSafeFraction = titleSafe
            for (preset in SubtitlePositionPreset.entries) {
                show(SubtitlePlacement(preset), text("Hello"))
                val inPlayer = manager.heightOf(SubtitlePlacement(preset), view).value
                val estimate = manager.heightOf(SubtitlePlacement(preset), null).value
                assertTrue(kotlin.math.abs(estimate - inPlayer) <= 1, "$preset at $titleSafe: $estimate, in the player $inPlayer")
            }
        }
    }

    @Test
    fun `a menu starts from where shifted text and a second subtitle put the block`() {
        val long = text(List(3) { "A line of dialogue that wraps when it is moved to one side of the picture" }.joinToString(" "))
        fun checkHeight(what: String) {
            for (preset in SubtitlePositionPreset.entries) {
                manager.moveSample = null
                show(SubtitlePlacement(preset, x = 20), long)
                val inMenu = manager.heightOf(SubtitlePlacement(preset, x = 20), view).value
                manager.moveSample = "Sample"
                assertEquals(manager.moveLayout.value!!.height, inMenu, "$what $preset")
            }
        }
        checkHeight("shifted")
        manager.secondaryTrack = ClockedCueTrack(listOf(TimedCue(0L, Long.MAX_VALUE, text("Zweite Zeile"))))
        checkHeight("two subtitles")
    }

    @Test
    fun `text moved only sideways stays on screen at every preset`() {
        val tall = text(List(14) { "A line of dialogue that wraps when it is moved to one side of the picture" }.joinToString(" "))
        manager.moveSample = "Sample"
        for (preset in SubtitlePositionPreset.entries) {
            show(SubtitlePlacement(preset, x = 20), tall)
            val layout = manager.moveLayout.value!!
            assertTrue(layout.text.top >= layout.pane.safeTop && layout.text.bottom <= layout.pane.safeBottom, "$preset $layout")
        }
    }

    @Test
    fun `a picture subtitle stays put`() {
        tracks = textTrack(MimeTypes.APPLICATION_PGS)
        show(SubtitlePlacement(), picture)
        val before = usual.single()

        show(SubtitlePlacement(y = 90), picture)
        assertEquals(emptyList(), moved)
        assertEquals(before.line to before.position, usual.single().let { it.line to it.position })
        assertEquals(FixedSubtitlePlace.Image, manager.fixedPlace.value)
    }

    @Test
    fun `starting to move leaves the text where the preset had it`() {
        for (preset in SubtitlePositionPreset.entries) {
            manager.moveSample = null
            show(SubtitlePlacement(preset), text("Hello"))
            manager.moveSample = "Sample"
            val start = assertNotNull(manager.moveLayout.value)
            show(SubtitlePlacement(preset, y = start.height), text("Hello"))
            val placed = assertNotNull(manager.moveLayout.value)
            // One step of height is about 8 px here.
            assertTrue(kotlin.math.abs(placed.text.top - start.text.top) <= 8, "$preset ${start.text} ${placed.text}")
        }
        assertNull(manager.fixedPlace.value)
    }

    @Test
    fun `a sample stands in while no line is on screen`() {
        show(SubtitlePlacement(y = 40))
        assertEquals(emptyList(), moved)
        manager.moveSample = "Subtitles will appear here"
        assertEquals("Subtitles will appear here", moved.single().text.toString())
        manager.moveSample = null
        assertEquals(emptyList(), moved)
        assertNull(manager.moveLayout.value)
    }

    /** An upright phone, with the picture across its middle. */
    private fun upright(placement: SubtitlePlacement, vararg shown: Cue) {
        videoSize = VideoSize(1920, 1080)
        show(placement, *shown)
        view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame).setAspectRatio(16f / 9f)
        repeat(2) {
            size(view, 900, 1600)
            manager.syncSubtitleVideoBounds(view)
        }
    }

    @Test
    fun `one saved place is over the picture on an upright phone and a sideways one`() {
        manager.moveSample = "Sample"
        for (y in listOf(0, 100)) {
            upright(SubtitlePlacement(y = y), text("Hello"))
            val layout = manager.moveLayout.value!!
            assertTrue(layout.text.top >= 546 && layout.text.bottom <= 1054, "y=$y ${layout.text}")
        }
        size(view, 1600, 900)
        show(SubtitlePlacement(y = 0), text("Hello"))
        assertEquals(900, manager.moveLayout.value!!.text.bottom)
    }

    @Test
    fun `a camera at the side of a sideways phone doesn't cover shifted text`() {
        windowInsets = WindowInsets.Builder().setInsets(WindowInsets.Type.displayCutout(), Insets.of(140, 0, 0, 0)).build()
        manager.moveSample = "Sample"
        val long = text("A long line that fills the whole width of the picture ".repeat(4))
        show(SubtitlePlacement(x = -20, y = 50), long)
        val layout = manager.moveLayout.value!!
        assertTrue(layout.text.left >= 140, "${layout.text}")
    }

    @Test
    fun `text below the picture stays there until it is moved up`() {
        upright(SubtitlePlacement(), text("Hello"))
        manager.moveSample = "Sample"
        val start = manager.moveLayout.value!!
        assertEquals(emptyList(), moved, "still drawn where the preset has it")
        assertTrue(start.text.top > 1054 && start.height < 0, "$start")
        assertEquals(start.usualPlace, start.text)

        val sideways = SubtitlePlacement().movedBy(right = 5, up = 0, measuredHeight = start.height)
        show(sideways, text("Hello"))
        assertEquals(start.text.top, manager.moveLayout.value!!.text.top)

        val up = SubtitlePlacement().movedBy(right = 0, up = 1, measuredHeight = start.height)
        assertEquals(0, up.y)
        show(up, text("Hello"))
        assertEquals(1053f, manager.moveLayout.value!!.text.bottom.toFloat(), 1f)
        assertEquals(0, start.dragged(SubtitlePlacement(), 0f, -5f).y)
    }

    @Test
    fun `two subtitles don't jump when moving starts or ends`() {
        manager.secondaryTrack = ClockedCueTrack(listOf(TimedCue(0L, Long.MAX_VALUE, text("Zweite Zeile"))))
        for (preset in SubtitlePositionPreset.entries) {
            manager.moveSample = null
            show(SubtitlePlacement(preset), text("Hello"))
            fun lines() = (usual + moved).map { it.text.toString() to it.line }
            val before = lines()
            assertEquals(2, before.size)
            manager.moveSample = "Sample"
            assertEquals(before, lines(), "$preset")
            manager.moveSample = null
            assertEquals(before, lines(), "$preset")
        }
    }
}
