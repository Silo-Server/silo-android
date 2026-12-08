package org.siloserver.silo.common.plugins

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.provider.Settings
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.siloserver.silo.common.emby.PlaybackExtrasApi
import org.siloserver.silo.common.emby.PlaybackExtrasApi.SegmentKind
import java.util.Locale
import kotlin.math.abs

/**
 * Infuse-style extras for the Silo+ player (films and episodes from Emby,
 * Jellyfin, Plex and plugin pages):
 *
 * - Skip Intro / Recap / Preview buttons from the server's markers, with an
 *   "automatically" option, and an Up Next card with a countdown at the
 *   credits (or near the end when the server has no credits marker).
 * - Eight picture modes: Fit, Fill, Stretch, 16:9, 4:3, 2.40:1 crop, 115%, 130%.
 * - Phone gestures: brightness (left) and volume (right) by swiping up and
 *   down, seeking by swiping sideways, double-tap the sides to jump 10 s.
 * - Chapter list, audio and subtitle lists, and a subtitle search through the
 *   server's subtitle providers (OpenSubtitles).
 *
 * The player activity owns playback; this class only reads it and asks the
 * activity (through [Host]) to change items or load subtitles.
 */
@OptIn(UnstableApi::class)
internal class PlusPlayerExtras(private val act: Activity, private val host: Host) {

    interface Host {
        val player: ExoPlayer?
        val playerView: PlayerView
        val isTv: Boolean
        /** Live TV: no skip markers, Up Next or seeking. */
        val isLive: Boolean
        /** The Emby, Jellyfin or Plex report spec of the item now playing, or null. */
        val serverSpec: JSONObject?
        /** The next item's name, or null when this is the last one. */
        fun nextTitle(): String?
        fun playNext()
        fun toggleControls()
        fun status(msg: String, hideAfterMs: Long)
        fun refreshLabels()
        /** Loads [sub] beside the video (rebuilding the stream at the same position) and selects it. */
        fun addSubtitle(sub: PlaybackExtrasApi.ExternalSub)
        fun styledButton(label: String, onClick: () -> Unit): Button
        fun styledLabel(sizeSp: Float, bold: Boolean): TextView
    }

    private val prefs = act.getSharedPreferences("silo_plus_player", Context.MODE_PRIVATE)
    private val scope = MainScope()
    private var disposed = false

    private var segments: List<PlaybackExtrasApi.Segment> = emptyList()
    var chapters: List<PlaybackExtrasApi.Chapter> = emptyList()
        private set
    /** Segments already skipped or waved away, so they don't come back. */
    private val handled = HashSet<Int>()
    private var upNextDismissed = false
    private var upNextLeftMs = UP_NEXT_COUNTDOWN_MS
    private var lastTick = 0L
    private var shownSkip = -1

    private lateinit var skipBtn: Button
    private lateinit var upNext: LinearLayout
    private lateinit var upNextName: TextView
    private lateinit var upNextCount: TextView

    // ---------- settings ----------

    /** Skip intros: "ask" (a button), "auto" (skip and say so) or "off". */
    var skipMode: String
        get() = prefs.getString("skip_mode", "ask") ?: "ask"
        private set(v) = prefs.edit().putString("skip_mode", v).apply()

    var upNextOn: Boolean
        get() = prefs.getBoolean("up_next", true)
        private set(v) = prefs.edit().putBoolean("up_next", v).apply()

    fun skipLabel() = "Skip intros: " + when (skipMode) {
        "auto" -> "Automatically"
        "off" -> "Never"
        else -> "Ask"
    }

    fun upNextLabel() = "Up next: " + if (upNextOn) "On" else "Off"

    fun cycleSkipMode() {
        skipMode = when (skipMode) {
            "ask" -> "auto"
            "auto" -> "off"
            else -> "ask"
        }
        host.refreshLabels()
    }

    fun toggleUpNext() {
        upNextOn = !upNextOn
        if (!upNextOn) hideUpNext()
        host.refreshLabels()
    }

    // ---------- setup ----------

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), act.resources.displayMetrics).toInt()

    private fun card() = GradientDrawable().apply {
        cornerRadius = dp(16).toFloat()
        setColor(Color.argb(235, 14, 16, 32))
        setStroke(dp(1), Color.argb(90, 255, 255, 255))
    }

    /** Adds the skip button and Up Next card to the player's [root]. */
    fun attach(root: FrameLayout) {
        val tv = host.isTv
        skipBtn = host.styledButton("Skip Intro") { skipShown() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (tv) 18f else 15f)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            visibility = View.GONE
            isFocusable = false
        }
        root.addView(skipBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = dp(if (tv) 72 else 56)
            rightMargin = dp(if (tv) 56 else 20)
        })

        upNext = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = card()
            setPadding(dp(18), dp(14), dp(18), dp(14))
            visibility = View.GONE
        }
        upNext.addView(host.styledLabel(if (tv) 14f else 12f, true).apply {
            text = "UP NEXT"
            setTextColor(Color.rgb(180, 168, 255))
            letterSpacing = 0.12f
        })
        upNextName = host.styledLabel(if (tv) 20f else 16f, true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        upNext.addView(upNextName, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        upNextCount = host.styledLabel(if (tv) 15f else 13f, false).apply { setTextColor(Color.rgb(200, 204, 225)) }
        upNext.addView(upNextCount, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        val buttons = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(host.styledButton("▶ Play now") { host.playNext() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
        buttons.addView(host.styledButton("Watch credits") { dismissUpNext() })
        upNext.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        if (tv) upNext.addView(host.styledLabel(12f, false).apply {
            text = "OK plays now · Back keeps watching"
            setTextColor(Color.rgb(150, 154, 180))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(upNext, FrameLayout.LayoutParams(dp(if (tv) 400 else 300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = dp(if (tv) 72 else 56)
            rightMargin = dp(if (tv) 56 else 20)
        })

        if (!tv) attachGestures(root)
        act.window.decorView.removeCallbacks(tick)
        act.window.decorView.post(tick)
    }

    fun dispose() {
        disposed = true
        scope.cancel()
        act.window.decorView.removeCallbacks(tick)
    }

    /** A new item started: forget the last one's markers. */
    fun reset() {
        segments = emptyList()
        chapters = emptyList()
        handled.clear()
        upNextDismissed = false
        upNextLeftMs = UP_NEXT_COUNTDOWN_MS
        if (::skipBtn.isInitialized) {
            hideSkip()
            hideUpNext()
        }
    }

    fun setExtras(e: PlaybackExtrasApi.Extras) {
        segments = e.segments
        chapters = e.chapters.sortedBy { it.startMs }
        handled.clear()
    }

    // ---------- skip markers and Up Next ----------

    private val tick = object : Runnable {
        override fun run() {
            if (disposed) return
            runCatching { update() }
            act.window.decorView.postDelayed(this, 400)
        }
    }

    private fun segmentEnd(s: PlaybackExtrasApi.Segment, durationMs: Long) =
        if (s.endMs == Long.MAX_VALUE) (if (durationMs > 0) durationMs else Long.MAX_VALUE) else s.endMs

    private fun update() {
        val now = System.currentTimeMillis()
        val elapsed = if (lastTick == 0L) 0L else (now - lastTick).coerceIn(0, 1000)
        lastTick = now
        val p = host.player
        if (p == null || host.isLive || !::skipBtn.isInitialized) {
            hideSkip()
            hideUpNext()
            return
        }
        val pos = p.currentPosition
        val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: -1L
        val idx = segments.indexOfFirst { pos >= it.startMs && pos < segmentEnd(it, dur) - 500 }
        val seg = segments.getOrNull(idx)
        val next = host.nextTitle()

        // Up Next: at the credits, or in the last seconds when the server has no credits marker.
        val inCredits = seg?.kind == SegmentKind.CREDITS
        val nearEnd = dur > 5 * 60_000 && segments.none { it.kind == SegmentKind.CREDITS } && dur - pos in 1..UP_NEXT_LEAD_MS
        if (next != null && upNextOn && !upNextDismissed && (inCredits || nearEnd)) {
            showUpNext(next)
            if (p.isPlaying) upNextLeftMs -= elapsed
            upNextCount.text = "Playing in ${((upNextLeftMs + 999) / 1000).coerceAtLeast(0)} s"
            if (upNextLeftMs <= 0) {
                hideUpNext()
                host.playNext()
            }
        } else {
            hideUpNext()
            if (!inCredits) upNextLeftMs = UP_NEXT_COUNTDOWN_MS
        }

        // Skip buttons. Credits that run to the end are Up Next's business.
        val skippable = seg != null && idx !in handled && skipMode != "off" &&
            !(seg.kind == SegmentKind.CREDITS && (seg.endMs == Long.MAX_VALUE || next != null))
        if (!skippable) {
            hideSkip()
            return
        }
        if (skipMode == "auto" && seg!!.kind != SegmentKind.CREDITS) {
            skip(idx)
            host.status("Skipped ${seg.kind.label.lowercase()}", 1800)
            return
        }
        showSkip(idx, seg!!)
    }

    private fun showSkip(idx: Int, s: PlaybackExtrasApi.Segment) {
        if (shownSkip == idx && skipBtn.visibility == View.VISIBLE) return
        shownSkip = idx
        skipBtn.text = "Skip ${s.kind.label}" + if (host.isTv) "  (OK)" else ""
        skipBtn.visibility = View.VISIBLE
    }

    private fun hideSkip() {
        shownSkip = -1
        if (::skipBtn.isInitialized) skipBtn.visibility = View.GONE
    }

    private fun skipShown() {
        if (shownSkip >= 0) skip(shownSkip)
    }

    private fun skip(idx: Int) {
        val p = host.player ?: return
        val s = segments.getOrNull(idx) ?: return
        handled += idx
        hideSkip()
        val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: -1L
        val to = segmentEnd(s, dur)
        if (to == Long.MAX_VALUE || (dur > 0 && to >= dur - 1000)) {
            if (host.nextTitle() != null) host.playNext() else if (dur > 0) p.seekTo(dur - 500)
        } else {
            p.seekTo(to)
        }
    }

    private fun showUpNext(name: String) {
        if (upNext.visibility == View.VISIBLE) return
        upNextName.text = name
        upNext.visibility = View.VISIBLE
        hideSkip()
    }

    private fun hideUpNext() {
        if (::upNext.isInitialized) upNext.visibility = View.GONE
    }

    private fun dismissUpNext() {
        upNextDismissed = true
        hideUpNext()
    }

    /** Remote keys while the controls are hidden. True when used. */
    fun handleKey(event: KeyEvent): Boolean {
        if (!::skipBtn.isInitialized) return false
        val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (!ok) return false
        if (upNext.visibility == View.VISIBLE) {
            hideUpNext()
            host.playNext()
            return true
        }
        if (skipBtn.visibility == View.VISIBLE) {
            skipShown()
            return true
        }
        return false
    }

    /** Back while the skip button or Up Next is up waves it away. True when used. */
    fun handleBack(): Boolean {
        if (!::skipBtn.isInitialized) return false
        if (upNext.visibility == View.VISIBLE) {
            dismissUpNext()
            return true
        }
        if (skipBtn.visibility == View.VISIBLE && shownSkip >= 0) {
            handled += shownSkip
            hideSkip()
            return true
        }
        return false
    }

    // ---------- chapters ----------

    fun showChapters() {
        val p = host.player ?: return
        if (chapters.isEmpty()) {
            host.status("No chapters for this one", 1800)
            return
        }
        val pos = p.currentPosition
        val current = chapters.indexOfLast { it.startMs <= pos }.coerceAtLeast(0)
        AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Chapters")
            .setSingleChoiceItems(chapters.map { "${clock(it.startMs)}   ${it.name}" }.toTypedArray(), current) { d, w ->
                d.dismiss()
                host.player?.seekTo(chapters[w].startMs)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------- picture modes ----------

    private val zoomNames = listOf("Fit", "Fill (crop)", "Stretch", "16:9", "4:3", "2.40:1 (remove bars)", "Zoom 115%", "Zoom 130%")

    /** 0..7, see [zoomNames]. Starts from the older three-way "aspect" setting. */
    var zoom: Int
        get() = prefs.getInt("zoom", -1).takeIf { it in zoomNames.indices } ?: when (prefs.getInt("aspect", AspectRatioFrameLayout.RESIZE_MODE_FIT)) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> 1
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> 2
            else -> 0
        }
        private set(v) = prefs.edit().putInt("zoom", v).apply()

    fun zoomLabel() = "Picture: " + zoomNames[zoom]

    fun showZoomPicker() {
        AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Picture")
            .setSingleChoiceItems(zoomNames.toTypedArray(), zoom) { d, w ->
                zoom = w
                d.dismiss()
                applyZoom()
                host.refreshLabels()
            }
            .show()
    }

    /** Applies the picture mode; call again when the video size or the screen changes. */
    fun applyZoom() {
        val pv = host.playerView
        val frame = pv.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        val mode = zoom
        pv.resizeMode = when (mode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        frame.scaleX = 1f
        frame.scaleY = 1f
        if (mode <= 2) return
        val vs = host.player?.videoSize
        val sw = pv.width.toFloat()
        val sh = pv.height.toFloat()
        if (sw <= 0f || sh <= 0f) {
            pv.post { if (!disposed) applyZoom() }
            return
        }
        when (mode) {
            5 -> {
                // A 2.40:1 picture letterboxed inside a wider-than-tall frame: zoom until the bars go.
                val ar = videoAspect(vs) ?: return
                val s = (2.40f / ar).coerceIn(1f, 2f)
                frame.scaleX = s
                frame.scaleY = s
            }
            6, 7 -> {
                val s = if (mode == 6) 1.15f else 1.30f
                frame.scaleX = s
                frame.scaleY = s
            }
            else -> {
                // Show the picture as 16:9 or 4:3 whatever its own shape, fitted to the screen.
                val ar = videoAspect(vs) ?: return
                val target = if (mode == 3) 16f / 9f else 4f / 3f
                fun fit(a: Float) = if (a > sw / sh) sw to sw / a else sh * a to sh
                val (cw, ch) = fit(ar)
                val (tw, th) = fit(target)
                frame.scaleX = tw / cw
                frame.scaleY = th / ch
            }
        }
    }

    private fun videoAspect(vs: androidx.media3.common.VideoSize?): Float? {
        if (vs == null || vs.width <= 0 || vs.height <= 0) return null
        return vs.width * vs.pixelWidthHeightRatio / vs.height
    }

    // ---------- audio and subtitle lists ----------

    private fun tracks(type: Int): List<Pair<Tracks.Group, Int>> {
        val p = host.player ?: return emptyList()
        val out = ArrayList<Pair<Tracks.Group, Int>>()
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) if (g.isTrackSupported(i)) out += g to i
        }
        return out
    }

    private fun codecName(f: Format): String? = when (f.sampleMimeType) {
        MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Atmos (DD+)"
        MimeTypes.AUDIO_E_AC3 -> "Dolby Digital Plus"
        MimeTypes.AUDIO_AC3 -> "Dolby Digital"
        MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
        MimeTypes.AUDIO_DTS_X -> "DTS:X"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_MPEG -> "MP3"
        MimeTypes.AUDIO_RAW -> "PCM"
        MimeTypes.APPLICATION_SUBRIP -> "SRT"
        MimeTypes.TEXT_SSA -> "ASS"
        MimeTypes.TEXT_VTT -> "WebVTT"
        MimeTypes.APPLICATION_PGS -> "PGS"
        MimeTypes.APPLICATION_VOBSUB -> "VobSub"
        else -> null
    }

    private fun channels(n: Int) = when (n) {
        Format.NO_VALUE, 0 -> null
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "${n}ch"
    }

    private fun trackName(f: Format, type: Int): String {
        val lang = f.language?.takeIf { it.isNotBlank() && it != "und" }?.let { code ->
            Locale(code).getDisplayLanguage(Locale.getDefault()).ifBlank { code }
        }
        val bits = listOfNotNull(
            lang,
            f.label?.takeIf { it.isNotBlank() && it != lang },
            codecName(f),
            if (type == C.TRACK_TYPE_AUDIO) channels(f.channelCount) else null,
            if (type == C.TRACK_TYPE_TEXT && (f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) "Forced" else null,
        ).distinct()
        return bits.joinToString(" · ").ifBlank { "Track" }
    }

    fun showAudioPicker() {
        val p = host.player ?: return
        val list = tracks(C.TRACK_TYPE_AUDIO)
        if (list.isEmpty()) {
            host.status("No audio tracks yet", 1500)
            return
        }
        val current = list.indexOfFirst { it.first.isTrackSelected(it.second) }
        AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Audio")
            .setSingleChoiceItems(list.map { trackName(it.first.getTrackFormat(it.second), C.TRACK_TYPE_AUDIO) }.toTypedArray(), current) { d, w ->
                d.dismiss()
                val pick = list[w]
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second))
                    .build()
                act.window.decorView.postDelayed({ host.refreshLabels() }, 300)
            }
            .show()
    }

    fun showSubtitlePicker() {
        val p = host.player ?: return
        val list = tracks(C.TRACK_TYPE_TEXT)
        val off = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val canSearch = host.serverSpec != null
        val names = ArrayList<String>()
        names += "Off"
        list.forEach { names += trackName(it.first.getTrackFormat(it.second), C.TRACK_TYPE_TEXT) }
        if (canSearch) names += "🔎 Find subtitles online…"
        val current = if (off) 0 else (list.indexOfFirst { it.first.isTrackSelected(it.second) } + 1).coerceAtLeast(0)
        AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Subtitles")
            .setSingleChoiceItems(names.toTypedArray(), current) { d, w ->
                d.dismiss()
                when {
                    w == 0 -> p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                    w <= list.size -> {
                        val pick = list[w - 1]
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second))
                            .build()
                    }
                    else -> searchSubtitles()
                }
                act.window.decorView.postDelayed({ host.refreshLabels() }, 300)
            }
            .show()
    }

    // ---------- subtitle search ----------

    fun searchSubtitles() {
        val spec = host.serverSpec ?: run {
            host.status("Subtitle search works for Emby, Jellyfin and Plex titles", 2500)
            return
        }
        val langs = PlaybackExtrasApi.searchLanguages()
        val last = prefs.getString("sub_lang", null)
        val sel = langs.indexOfFirst { it.first == last }.coerceAtLeast(0)
        AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Find subtitles in")
            .setSingleChoiceItems(langs.map { it.second }.toTypedArray(), sel) { d, w ->
                d.dismiss()
                prefs.edit().putString("sub_lang", langs[w].first).apply()
                runSearch(spec, langs[w].first, langs[w].second)
            }
            .show()
    }

    private fun runSearch(spec: JSONObject, lang: String, langName: String) {
        host.status("Looking for $langName subtitles…", 0)
        scope.launch {
            val results = try {
                PlaybackExtrasApi.searchSubtitles(act, spec, lang)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                host.status(searchError(spec, t), 4000)
                return@launch
            }
            if (results.isEmpty()) {
                host.status("No $langName subtitles found for this one", 2500)
                return@launch
            }
            host.status("", 0)
            AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("$langName subtitles (${results.size})")
                .setItems(results.map { if (it.detail.isBlank()) it.title else "${it.title}\n${it.detail}" }.toTypedArray()) { _, w ->
                    download(spec, results[w])
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun download(spec: JSONObject, r: PlaybackExtrasApi.SubResult) {
        host.status("Downloading subtitles…", 0)
        scope.launch {
            val sub = try {
                PlaybackExtrasApi.downloadSubtitle(act, spec, r)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                host.status("Couldn't get those subtitles: ${t.message}", 4000)
                return@launch
            }
            host.addSubtitle(sub)
            host.status("Subtitles added", 1800)
        }
    }

    private fun searchError(spec: JSONObject, t: Throwable): String {
        val plex = spec.optString("kind") == "plex"
        val m = t.message.orEmpty()
        return when {
            plex && (m.contains("401") || m.contains("403")) -> "Plex subtitle search needs Plex Pass on the server's account."
            m.contains("404") || m.contains("400") -> "This server has no subtitle search. Add the OpenSubtitles plugin in its settings."
            else -> "Couldn't search for subtitles: $m"
        }
    }

    // ---------- phone gestures ----------

    private enum class Drag { NONE, SEEK, BRIGHTNESS, VOLUME }

    private var drag = Drag.NONE
    private var dragStartPos = 0L
    private var dragTarget = 0L
    private var brightness = -1f
    private var volumeLevel = -1f
    private val audio by lazy { act.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachGestures(root: View) {
        val detector = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                root.performClick()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val p = host.player ?: return false
                if (host.isLive) return false
                val w = root.width.takeIf { it > 0 } ?: return false
                when {
                    e.x < w / 3f -> {
                        p.seekTo((p.currentPosition - 10_000).coerceAtLeast(0))
                        host.status("⏪ 10 s", 700)
                    }
                    e.x > w * 2f / 3f -> {
                        p.seekTo(p.currentPosition + 10_000)
                        host.status("10 s ⏩", 700)
                    }
                    else -> {
                        if (p.isPlaying) p.pause() else p.play()
                        host.status(if (p.isPlaying) "▶" else "❚❚", 600)
                    }
                }
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                val start = e1 ?: return false
                val w = root.width.toFloat()
                val h = root.height.toFloat()
                if (w <= 0f || h <= 0f) return false
                // Leave the screen edges to Android's own gestures.
                if (start.y < h * 0.06f || start.y > h * 0.94f) return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                if (drag == Drag.NONE) {
                    if (abs(dx) < dp(16) && abs(dy) < dp(16)) return true
                    drag = when {
                        abs(dx) > abs(dy) -> if (host.isLive || host.player == null) return true else Drag.SEEK
                        start.x < w / 2f -> Drag.BRIGHTNESS
                        else -> Drag.VOLUME
                    }
                    dragStartPos = host.player?.currentPosition ?: 0L
                }
                when (drag) {
                    Drag.SEEK -> {
                        val p = host.player ?: return true
                        val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return true
                        // A full swipe across the screen covers up to 5 minutes.
                        val span = dur.coerceIn(60_000, 5 * 60_000).toFloat()
                        dragTarget = (dragStartPos + (dx / w * span).toLong()).coerceIn(0, dur - 1000)
                        val diff = dragTarget - dragStartPos
                        host.status("${if (diff >= 0) "+" else "−"}${clock(abs(diff))}   ${clock(dragTarget)} / ${clock(dur)}", 0)
                    }
                    Drag.BRIGHTNESS -> {
                        if (brightness < 0f) brightness = currentBrightness()
                        brightness = (brightness + distanceY / (h * 0.8f)).coerceIn(0.01f, 1f)
                        val lp = act.window.attributes
                        lp.screenBrightness = brightness
                        act.window.attributes = lp
                        host.status("☀ Brightness ${(brightness * 100).toInt()}%", 900)
                    }
                    Drag.VOLUME -> {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        if (volumeLevel < 0f) volumeLevel = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                        volumeLevel = (volumeLevel + distanceY / (h * 0.8f) * max).coerceIn(0f, max.toFloat())
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, volumeLevel.toInt(), 0)
                        host.status("🔊 Volume ${(volumeLevel / max * 100).toInt()}%", 900)
                    }
                    Drag.NONE -> Unit
                }
                return true
            }
        })
        root.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (drag == Drag.SEEK) {
                    host.player?.seekTo(dragTarget)
                    host.status("", 0)
                }
                drag = Drag.NONE
                volumeLevel = -1f
            }
            true
        }
    }

    private fun currentBrightness(): Float {
        val set = act.window.attributes.screenBrightness
        if (set >= 0f) return set
        return runCatching { Settings.System.getInt(act.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f)
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private companion object {
        const val UP_NEXT_COUNTDOWN_MS = 10_000L
        /** Without a credits marker, Up Next shows this long before the end. */
        const val UP_NEXT_LEAD_MS = 25_000L
    }
}
