package org.siloserver.silo.common.plugins

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.CookieHandler
import java.net.URLEncoder
import java.text.DateFormat
import java.util.Date

/**
 * Silo+'s native player for the Xtream IPTV plugin: live channels with
 * zapping, and movies/episodes. Media3 plays the stream, which lets the
 * viewer choose hardware or software video decoding, set the volume, use
 * picture-in-picture, and overlay Sports Hub live scores.
 *
 * Started from the plugin page through the `SiloPlus` JavaScript bridge with
 * the plugin's base URL and the list to play. Stream URLs come from the
 * plugin's `/api/play` route: the provider's direct link when the viewer may
 * see links, otherwise the plugin's HLS proxy (signed in with the shared
 * plugin cookie).
 */
@OptIn(UnstableApi::class)
class LiveTvPlayerActivity : Activity() {

    private data class Entry(val type: String, val id: String, val name: String, val num: Long, val ext: String)

    private val scope = MainScope()
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("silo_plus_player", Context.MODE_PRIVATE) }
    private val isTv by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    }

    private lateinit var base: String
    private var sportsBase: String = ""
    private var entries: List<Entry> = emptyList()
    private var index = 0
    private val live get() = entries.getOrNull(index)?.type == "live"

    private var player: ExoPlayer? = null
    private var currentUrl: String? = null
    private var currentUa: String? = null
    private var retried = false
    private var loadJob: Job? = null
    private var tickerJob: Job? = null
    private var previousCookieHandler: CookieHandler? = null

    private lateinit var root: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var info: LinearLayout
    private lateinit var infoTitle: TextView
    private lateinit var infoSub: TextView
    private lateinit var status: TextView
    private lateinit var ticker: TextView
    private lateinit var tickerScroll: HorizontalScrollView
    private lateinit var controls: LinearLayout
    private lateinit var decoderBtn: Button
    private lateinit var scoresBtn: Button
    private lateinit var formatBtn: Button
    private lateinit var aspectBtn: Button
    private lateinit var volumeBar: SeekBar
    private lateinit var volumeLabel: TextView
    private var digits = ""

    // ---------- settings ----------

    private var decoder: String
        get() = prefs.getString("decoder", "auto") ?: "auto"
        set(v) = prefs.edit().putString("decoder", v).apply()
    private var scoresOn: Boolean
        get() = prefs.getBoolean("scores", false)
        set(v) = prefs.edit().putBoolean("scores", v).apply()
    private var scoresTop: Boolean
        get() = prefs.getBoolean("scores_top", false)
        set(v) = prefs.edit().putBoolean("scores_top", v).apply()
    private var format: String
        get() = prefs.getString("format", "ts") ?: "ts"
        set(v) = prefs.edit().putString("format", v).apply()
    private var volume: Int
        get() = prefs.getInt("volume", 100)
        set(v) = prefs.edit().putInt("volume", v.coerceIn(0, 100)).apply()
    private var aspect: Int
        get() = prefs.getInt("aspect", AspectRatioFrameLayout.RESIZE_MODE_FIT)
        set(v) = prefs.edit().putInt("aspect", v).apply()

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val spec = runCatching { JSONObject(intent.getStringExtra(EXTRA_SPEC).orEmpty()) }.getOrNull()
        if (spec == null) {
            finish()
            return
        }
        base = spec.optString("base").trimEnd('/')
        sportsBase = spec.optString("sports").trimEnd('/')
        entries = parseEntries(spec.optJSONArray("items"))
        index = spec.optInt("index").coerceIn(0, (entries.size - 1).coerceAtLeast(0))
        if (base.isEmpty() || entries.isEmpty()) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.setBackgroundColor(Color.BLACK)
        previousCookieHandler = CookieHandler.getDefault()
        CookieHandler.setDefault(PluginSession.CookieBridge())
        buildUi()
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
        hideSystemBars()
        playCurrent()
        restartTicker()
    }

    override fun onDestroy() {
        scope.cancel()
        ui.removeCallbacksAndMessages(null)
        releasePlayer()
        if (CookieHandler.getDefault() is PluginSession.CookieBridge) CookieHandler.setDefault(previousCookieHandler)
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        // Leaving (not PiP): stop so the stream doesn't hold a provider connection.
        if (!isInPip()) player?.pause()
    }

    override fun onStart() {
        super.onStart()
        player?.let { if (!it.isPlaying && it.playbackState != Player.STATE_ENDED) it.play() }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Phone: Home while playing drops into picture-in-picture.
        if (!isTv && player?.isPlaying == true) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            controls.visibility = View.GONE
            info.visibility = View.GONE
            tickerScroll.visibility = View.GONE
            playerView.useController = false
        } else {
            applyTickerVisibility()
        }
    }

    private fun isInPip(): Boolean = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode

    private fun parseEntries(arr: JSONArray?): List<Entry> {
        if (arr == null) return emptyList()
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.opt("id")?.toString().orEmpty()
            if (id.isEmpty()) continue
            out += Entry(o.optString("type", "live"), id, o.optString("name"), o.optLong("num"), o.optString("ext"))
        }
        return out
    }

    // ---------- UI ----------

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun pill(fill: Int, stroke: Int) = GradientDrawable().apply {
        cornerRadius = dp(22).toFloat()
        setColor(fill)
        setStroke(dp(2), stroke)
    }

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 15f else 13f)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), pill(Color.argb(240, 124, 92, 255), Color.WHITE))
            addState(intArrayOf(android.R.attr.state_pressed), pill(Color.argb(240, 124, 92, 255), Color.WHITE))
            addState(intArrayOf(), pill(Color.argb(200, 30, 34, 60), Color.argb(80, 255, 255, 255)))
        }
        stateListAnimator = null
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(14), dp(8), dp(14), dp(8))
        isFocusable = true
        setOnClickListener {
            onClick()
            pokeControls()
        }
    }

    @SuppressLint("SetTextI18n")
    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        playerView = PlayerView(this).apply {
            setShutterBackgroundColor(Color.BLACK)
            setKeepContentOnPlayerReset(true)
            resizeMode = aspect
            useController = false
            controllerAutoShow = false
            // No lingering play button: it only reappears while the controls are up.
            controllerShowTimeoutMs = 3000
            setShowPlayButtonIfPlaybackIsSuppressed(false)
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            isFocusable = false
        }
        root.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Channel info (top-left).
        info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(210, 0, 0, 0), Color.TRANSPARENT))
            setPadding(dp(if (isTv) 48 else 18), dp(if (isTv) 28 else 14), dp(24), dp(40))
            visibility = View.GONE
        }
        infoTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 26f else 19f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        infoSub = TextView(this).apply {
            setTextColor(Color.rgb(210, 214, 235))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 17f else 14f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        info.addView(infoTitle)
        info.addView(infoSub)
        root.addView(info, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Centre status (tuning, errors, number entry).
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 20f else 16f)
            gravity = Gravity.CENTER
            background = pill(Color.argb(210, 10, 12, 26), Color.argb(60, 255, 255, 255))
            setPadding(dp(22), dp(14), dp(22), dp(14))
            visibility = View.GONE
        }
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            leftMargin = dp(32)
            rightMargin = dp(32)
        })

        // Sports Hub score ticker.
        ticker = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 18f else 14f)
            isSingleLine = true
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }
        tickerScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            setBackgroundColor(Color.argb(200, 8, 10, 24))
            addView(ticker)
            visibility = View.GONE
        }
        root.addView(tickerScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // Controls (bottom): channel, volume, decoder, scores, format, aspect, PiP.
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Color.argb(230, 0, 0, 0), Color.TRANSPARENT))
            setPadding(dp(if (isTv) 48 else 12), dp(36), dp(if (isTv) 48 else 12), dp(if (isTv) 28 else 14))
            visibility = View.GONE
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun add(row: LinearLayout, v: View, weight: Float = 0f) {
            val lp = LinearLayout.LayoutParams(if (weight > 0f) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
            lp.rightMargin = dp(8)
            row.addView(v, lp)
        }
        if (entries.any { it.type == "live" } || entries.size > 1) {
            add(row1, button(if (entries.any { it.type == "live" }) "▲ Ch" else "◀ Prev") { step(-1) })
            add(row1, button(if (entries.any { it.type == "live" }) "▼ Ch" else "Next ▶") { step(1) })
        }
        add(row1, button("−") { changeVolume(volume - 10) })
        volumeBar = SeekBar(this).apply {
            max = 100
            progress = volume
            isFocusable = true
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) changeVolume(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        add(row1, volumeBar, 1f)
        add(row1, button("+") { changeVolume(volume + 10) })
        volumeLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 15f else 13f)
            minWidth = dp(48)
        }
        add(row1, volumeLabel)

        decoderBtn = button("") { cycleDecoder() }
        scoresBtn = button("") { toggleScores() }
        formatBtn = button("") { cycleFormat() }
        aspectBtn = button("") { cycleAspect() }
        add(row2, decoderBtn)
        add(row2, scoresBtn)
        if (sportsBase.isNotEmpty()) add(row2, button("Scores top/bottom") { scoresTop = !scoresTop; applyTickerVisibility() })
        if (entries.any { it.type == "live" }) add(row2, formatBtn)
        add(row2, aspectBtn)
        if (Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            add(row2, button("Picture-in-picture") { enterPip() })
        }
        controls.addView(row1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        val scroll2 = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row2)
        }
        controls.addView(scroll2)
        root.addView(controls, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        root.setOnClickListener { if (controls.visibility == View.VISIBLE) hideControls() else showControls() }
        refreshLabels()
    }

    @SuppressLint("SetTextI18n")
    private fun refreshLabels() {
        decoderBtn.text = "Decoding: " + when (decoder) {
            "hw" -> "Hardware"
            "sw" -> "Software"
            else -> "Auto"
        }
        scoresBtn.text = when {
            sportsBase.isEmpty() -> "Scores: Sports Hub not installed"
            scoresOn -> "Live scores: On"
            else -> "Live scores: Off"
        }
        scoresBtn.isEnabled = sportsBase.isNotEmpty()
        formatBtn.text = "Stream: " + if (format == "hls") "HLS" else "TS"
        aspectBtn.text = "Picture: " + when (aspect) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom"
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Stretch"
            else -> "Fit"
        }
        volumeLabel.text = "$volume%"
        if (volumeBar.progress != volume) volumeBar.progress = volume
    }

    private val hideControlsRunnable = Runnable { hideControls() }
    private val hideInfoRunnable = Runnable { if (controls.visibility != View.VISIBLE) info.visibility = View.GONE }
    private val hideStatusRunnable = Runnable { status.visibility = View.GONE }

    private fun showControls() {
        if (isInPip()) return
        controls.visibility = View.VISIBLE
        info.visibility = View.VISIBLE
        if (!live) {
            playerView.useController = true
            playerView.showController()
        }
        val first = (controls.getChildAt(0) as? ViewGroup)?.getChildAt(0)
        if (!controls.hasFocus()) first?.requestFocus()
        pokeControls()
    }

    private fun pokeControls() {
        ui.removeCallbacks(hideControlsRunnable)
        ui.postDelayed(hideControlsRunnable, 8000)
    }

    private fun hideControls() {
        controls.visibility = View.GONE
        info.visibility = View.GONE
        // Media3's own controller (pause/seek) never stays up on its own; on
        // TV it could otherwise keep focus and sit on screen.
        playerView.hideController()
        playerView.useController = false
        ui.removeCallbacks(hideControlsRunnable)
        root.requestFocus()
    }

    private fun flashInfo() {
        info.visibility = View.VISIBLE
        ui.removeCallbacks(hideInfoRunnable)
        ui.postDelayed(hideInfoRunnable, 5000)
    }

    private fun showStatus(text: String, hideAfterMs: Long = 0) {
        status.text = text
        status.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        ui.removeCallbacks(hideStatusRunnable)
        if (hideAfterMs > 0) ui.postDelayed(hideStatusRunnable, hideAfterMs)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    // ---------- settings actions ----------

    private fun changeVolume(v: Int) {
        volume = v
        player?.volume = volume / 100f
        refreshLabels()
        if (controls.visibility != View.VISIBLE) showStatus("Volume $volume%", 1200)
    }

    private fun cycleDecoder() {
        decoder = when (decoder) {
            "auto" -> "hw"
            "hw" -> "sw"
            else -> "auto"
        }
        refreshLabels()
        // The decoder is picked when the player is built, so rebuild it.
        val pos = player?.currentPosition ?: 0L
        releasePlayer()
        currentUrl?.let { startStream(it, currentUa, if (live) 0L else pos) }
    }

    private fun toggleScores() {
        if (sportsBase.isEmpty()) return
        scoresOn = !scoresOn
        refreshLabels()
        restartTicker()
    }

    private fun cycleFormat() {
        format = if (format == "hls") "ts" else "hls"
        refreshLabels()
        if (live) playCurrent()
    }

    private fun cycleAspect() {
        aspect = when (aspect) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        playerView.resizeMode = aspect
        refreshLabels()
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < 26) return
        val size = player?.videoSize
        val ratio = if (size != null && size.width > 0 && size.height > 0) {
            val r = size.width.toFloat() / size.height
            if (r in 0.42f..2.38f) Rational(size.width, size.height) else Rational(16, 9)
        } else {
            Rational(16, 9)
        }
        runCatching {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(ratio).build())
        }
    }

    // ---------- playback ----------

    private fun step(delta: Int) {
        if (entries.size < 2) return
        index = (index + delta + entries.size) % entries.size
        playCurrent()
    }

    private fun jumpToNumber(n: Long) {
        val i = entries.indexOfFirst { it.num == n }
        if (i >= 0) {
            index = i
            playCurrent()
        } else {
            showStatus("No channel $n in this list", 2000)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun playCurrent() {
        val e = entries.getOrNull(index) ?: return
        retried = false
        infoTitle.text = (if (e.num > 0 && e.type == "live") "${e.num} · " else "") + e.name
        infoSub.text = ""
        flashInfo()
        showStatus(if (e.type == "live") "Tuning…" else "Loading…")
        playerView.useController = false
        loadJob?.cancel()
        loadJob = scope.launch {
            val r = try {
                PluginSession.getJson("$base/api/play?type=${enc(e.type)}&id=${enc(e.id)}&ext=${enc(e.ext)}")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                showStatus("Can't play ${e.name}: ${t.message}")
                return@launch
            }
            val direct = r.optString(if (e.type == "live" && format == "hls") "link_hls" else "link")
            val ua = r.optString("user_agent").ifBlank { null }
            val url = when {
                direct.isNotBlank() -> direct
                e.type == "live" -> r.optString("hls").let { absolute(it) }
                else -> null
            }
            if (url.isNullOrBlank()) {
                showStatus("This file can only play on the IPTV page. Ask your Silo admin to allow direct links.")
                return@launch
            }
            startStream(url, if (direct.isNotBlank()) ua else null, 0L)
            if (e.type == "live") loadEpg(e)
        }
    }

    private fun absolute(path: String): String =
        if (path.startsWith("http://") || path.startsWith("https://")) path else "$base/${path.trimStart('/')}"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun buildPlayer(): ExoPlayer {
        val mode = decoder
        val renderers = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector { mimeType, secure, tunneling ->
                val infos = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
                if (!MimeTypes.isVideo(mimeType)) {
                    infos
                } else {
                    when (mode) {
                        "hw" -> infos.filter { it.hardwareAccelerated }.ifEmpty { infos }
                        "sw" -> infos.filter { it.softwareOnly }.ifEmpty { infos }
                        else -> infos
                    }
                }
            }
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setUserAgent(currentUa ?: DEFAULT_UA)
        return ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .build().also { p ->
                p.volume = volume / 100f
                p.playWhenReady = true
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        when (state) {
                            Player.STATE_BUFFERING -> if (status.visibility != View.VISIBLE) showStatus("Buffering…")
                            Player.STATE_READY -> {
                                showStatus("")
                                if (controls.visibility != View.VISIBLE) {
                                    playerView.hideController()
                                    playerView.useController = false
                                }
                            }
                            Player.STATE_ENDED -> if (!live && index < entries.size - 1) step(1) else if (live) restartStream()
                            else -> Unit
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                            p.seekToDefaultPosition()
                            p.prepare()
                            return
                        }
                        if (!retried) {
                            retried = true
                            showStatus("Reconnecting…")
                            ui.postDelayed({ restartStream() }, 2000)
                            return
                        }
                        val decoderHint = if (error.errorCode in 4001..4005) " Try a different decoding mode." else ""
                        showStatus("This stream won't play (${error.errorCodeName}).$decoderHint")
                    }
                })
            }
    }

    private fun startStream(url: String, ua: String?, positionMs: Long) {
        currentUrl = url
        if (ua != currentUa) {
            currentUa = ua
            releasePlayer()
        }
        val p = player ?: buildPlayer().also {
            player = it
            playerView.player = it
        }
        val item = MediaItem.Builder().setUri(url).apply {
            if (url.substringBefore('?').endsWith(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        p.setMediaItem(item, if (positionMs > 0) positionMs else C.TIME_UNSET)
        p.prepare()
        p.play()
    }

    private fun restartStream() {
        val url = currentUrl ?: return
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
        startStream(url, currentUa, 0L)
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    private fun loadEpg(e: Entry) {
        scope.launch {
            val r = runCatching { PluginSession.getJson("$base/api/epg?ids=${enc(e.id)}") }.getOrNull() ?: return@launch
            if (entries.getOrNull(index)?.id != e.id) return@launch
            val list = r.optJSONObject("epg")?.optJSONArray(e.id) ?: return@launch
            val now = System.currentTimeMillis() / 1000
            val fmt = DateFormat.getTimeInstance(DateFormat.SHORT)
            val parts = ArrayList<String>()
            for (i in 0 until list.length()) {
                val p = list.optJSONObject(i) ?: continue
                val start = p.optLong("start")
                val stop = p.optLong("stop")
                val title = p.optString("title")
                if (start <= now && (stop == 0L || stop > now)) {
                    parts.add(0, "Now: $title")
                } else if (start > now && parts.size < 2) {
                    parts += "Next ${fmt.format(Date(start * 1000))}: $title"
                }
            }
            infoSub.text = parts.take(2).joinToString("   ·   ")
        }
    }

    // ---------- sports ticker ----------

    private fun applyTickerVisibility() {
        val show = scoresOn && sportsBase.isNotEmpty() && !isInPip() && ticker.text.isNotEmpty()
        tickerScroll.visibility = if (show) View.VISIBLE else View.GONE
        (tickerScroll.layoutParams as FrameLayout.LayoutParams).gravity = if (scoresTop) Gravity.TOP else Gravity.BOTTOM
        tickerScroll.requestLayout()
    }

    private fun restartTicker() {
        tickerJob?.cancel()
        if (!scoresOn || sportsBase.isEmpty()) {
            applyTickerVisibility()
            return
        }
        tickerJob = scope.launch {
            var offset = 0
            var lastFetch = 0L
            while (isActive) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastFetch > 30_000) {
                    lastFetch = nowMs
                    val r = runCatching { PluginSession.getJson("$sportsBase/api/ticker") }.getOrNull()
                    val items = r?.optJSONArray("items")
                    if (items != null) {
                        val parts = ArrayList<String>()
                        for (i in 0 until items.length()) {
                            val it = items.optJSONObject(i) ?: continue
                            val league = it.optString("league")
                            val text = it.optString("text")
                            val live = it.optString("state") == "live"
                            if (text.isNotBlank()) parts += (if (live) "● " else "") + (if (league.isNotBlank()) "$league  " else "") + text
                        }
                        ticker.text = if (parts.isEmpty()) "No live scores right now" else parts.joinToString("      ")
                        applyTickerVisibility()
                    }
                }
                // Scroll the strip a few pixels per frame, wrapping round.
                val max = (ticker.width - tickerScroll.width).coerceAtLeast(0)
                if (max > 0 && tickerScroll.visibility == View.VISIBLE) {
                    offset = if (offset >= max + dp(80)) -tickerScroll.width / 2 else offset + dp(2)
                    tickerScroll.scrollTo(offset.coerceIn(0, max), 0)
                } else {
                    offset = 0
                }
                delay(33)
            }
        }
    }

    // ---------- keys ----------

    private val digitsRunnable = Runnable {
        val n = digits.toLongOrNull()
        digits = ""
        if (n != null) jumpToNumber(n)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_ESCAPE) {
            handleBack()
            return true
        }
        if (controls.visibility == View.VISIBLE) {
            pokeControls()
            return super.dispatchKeyEvent(event)
        }
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && live) {
            digits = (digits + (code - KeyEvent.KEYCODE_0)).takeLast(5)
            showStatus(digits)
            ui.removeCallbacks(digitsRunnable)
            ui.postDelayed(digitsRunnable, 1500)
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP ->
                if (live || entries.size > 1) { step(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN ->
                if (live || entries.size > 1) { step(1); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (live) changeVolume(volume - 5) else player?.let { it.seekTo((it.currentPosition - 10_000).coerceAtLeast(0)) }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (live) changeVolume(volume + 5) else player?.let { it.seekTo(it.currentPosition + 30_000) }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player?.let { if (it.isPlaying) it.pause() else it.play() }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                showControls()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleBack() {
        when {
            controls.visibility == View.VISIBLE -> hideControls()
            else -> finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    companion object {
        private const val EXTRA_SPEC = "org.siloserver.silo.plugins.PLAYER_SPEC"
        private const val DEFAULT_UA = "VLC/3.0.21 LibVLC/3.0.21"

        /** Starts the player with the JSON spec the plugin page sends. */
        fun start(context: Context, spec: String) {
            context.startActivity(Intent(context, LiveTvPlayerActivity::class.java).putExtra(EXTRA_SPEC, spec))
        }
    }
}
