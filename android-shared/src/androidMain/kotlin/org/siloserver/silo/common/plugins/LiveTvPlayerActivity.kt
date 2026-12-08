package org.siloserver.silo.common.plugins

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.StateListDrawable
import android.net.Uri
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
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.PlaybackExtrasApi
import org.siloserver.silo.common.player.HdrDisplayController
import org.siloserver.silo.common.player.RefreshRateMatcher
import org.siloserver.silo.common.player.audio.DelayAudioProcessor
import java.net.CookieHandler
import java.lang.ref.WeakReference
import java.net.URLEncoder
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Silo+'s native player for the Xtream IPTV plugin: live channels and
 * movies/episodes, played by Media3.
 *
 * Live TV: channel zapping (D-pad, channel keys, number entry, last channel),
 * a TV guide (Back or the Guide key) with the channel carrying on in a small
 * window, now/next from the plugin's EPG, auto frame rate (Silo's display
 * mode matchers), hardware/software decoding, audio and subtitle tracks,
 * volume, aspect, stream info, a sleep timer, picture-in-picture, automatic
 * reconnects and a Sports Hub live-score ticker.
 *
 * Started from the plugin page through the `SiloPlus` JavaScript bridge with
 * the plugin's base URL and the list to play. Stream URLs come from the
 * plugin's `/api/play` route: the provider's direct link when the viewer may
 * see links, otherwise the plugin's HLS proxy (signed in with the shared
 * plugin cookie).
 */
@OptIn(UnstableApi::class)
class LiveTvPlayerActivity : Activity() {

    /**
     * One thing to play. Live channels, movies and episodes come from the IPTV
     * plugin's play API; other plugin pages (the debrid page) pass "resolve",
     * a path under their base that answers with a short-lived file URL.
     */
    private data class Entry(
        val type: String, val id: String, val name: String, val num: Long, val ext: String,
        val resolve: String = "", val url: String = "",
        /** Where to start, for a resume point (Emby). */
        val startMs: Long = 0L,
        /** Set for Emby items: who to tell about playback, so resume points and watched state sync. */
        val emby: JSONObject? = null,
        /** Subtitle files to load beside the video (Silo+ network shares): url, mime, language, label. */
        val subs: JSONArray? = null,
    ) {
        /** An Emby, Jellyfin or Plex item (not a network-share file, which reports only to this device). */
        val server: JSONObject? get() = emby?.takeIf { it.optString("kind") != org.siloserver.silo.common.plus.shares.ShareResume.KIND }
    }
    private data class Prog(val title: String, val desc: String, val start: Long, val stop: Long)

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
    private var lastIndex = -1
    private val live get() = entries.getOrNull(index)?.type == "live" && catchup == null

    // Catch-up: a recorded programme playing instead of the live channel.
    private var catchup: GuideGridView.Programme? = null
    private var catchupAlt: String? = null
    private val hasLive get() = entries.any { it.type == "live" }

    private var player: ExoPlayer? = null
    private var currentUrl: String? = null
    private var currentUa: String? = null
    private var retries = 0
    private var loadJob: Job? = null
    private var tickerJob: Job? = null
    private var sleepJob: Job? = null
    private var sleepMinutes = 0
    private var previousCookieHandler: CookieHandler? = null
    private var decoderName: String = ""

    // Auto frame rate
    private val rateMatcher = RefreshRateMatcher()
    private val modeMatcher = HdrDisplayController()
    private val frameTimes = LongArray(48)
    @Volatile private var frameCount = 0
    @Volatile private var measuredFps = 0f
    private var afrApplied = ""

    // EPG cache for the guide and info bar
    private val epg = HashMap<String, List<Prog>>()
    private val epgLoading = HashSet<String>()
    private var pendingGuidePos = 0
    private val guideSettle = Runnable {
        if (guide.visibility == View.VISIBLE) {
            showGuideDetail(pendingGuidePos)
            loadGuideEpg(pendingGuidePos)
        }
    }
    // Channels that keep catch-up (recorded programmes), as the plugin reports them.
    private val archiveIds = HashSet<String>()

    private lateinit var root: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var info: LinearLayout
    private lateinit var infoTitle: TextView
    private lateinit var infoSub: TextView
    private lateinit var status: TextView
    private lateinit var statsView: TextView
    private lateinit var ticker: TextView
    private lateinit var tickerScroll: HorizontalScrollView
    private lateinit var controls: LinearLayout
    private lateinit var decoderBtn: Button
    private lateinit var afrBtn: Button
    private lateinit var scoresBtn: Button
    private lateinit var formatBtn: Button
    private lateinit var aspectBtn: Button
    private lateinit var skipModeBtn: Button
    private lateinit var upNextBtn: Button
    private lateinit var audioBtn: Button
    private lateinit var subsBtn: Button
    private lateinit var sleepBtn: Button
    private lateinit var clockBtn: Button
    private lateinit var clockView: TextView
    private lateinit var volumeBar: SeekBar
    private lateinit var volumeLabel: TextView
    private lateinit var guide: LinearLayout
    private lateinit var guideList: ListView
    private lateinit var guideClock: TextView
    private lateinit var guideDetail: TextView
    private var guideAdapter: GuideAdapter? = null
    private lateinit var gridWrap: FrameLayout
    private lateinit var grid: GuideGridView
    private lateinit var gridDetail: TextView
    private val gridLoading = HashSet<String>()
    private val gridVisible get() = ::gridWrap.isInitialized && gridWrap.visibility == View.VISIBLE

    // Sports on TV: fixtures from Sports Hub matched to channels.
    private data class SportEvent(
        val id: String, val league: String, val line: String, val meta: String, val state: String,
        val start: Long, val query: String, val score: String,
    )
    private lateinit var sportsPanel: LinearLayout
    private lateinit var sportsList: ListView
    private lateinit var sportsNote: TextView
    private var sportsEvents: List<SportEvent> = emptyList()
    private val sportsMatches = HashMap<String, List<JSONObject>>()
    private val sportsMatching = HashSet<String>()
    private var sportsAdapter: SportsAdapter? = null
    private var sportsJob: Job? = null
    private val sportsVisible get() = ::sportsPanel.isInitialized && sportsPanel.visibility == View.VISIBLE
    private val followed = LinkedHashMap<String, SportEvent>()
    private var followJob: Job? = null
    private lateinit var alertView: TextView
    private var alertChannel: JSONObject? = null
    private var digits = ""
    private var guideOnStart = false
    private var gridOnStart = false

    // Lifecycle: picture-in-picture and background handling.
    private var wasInPip = false
    private var stoppedInBackground = false

    // Silo+ Infuse-style extras: skip markers, Up Next, picture modes, gestures, track lists.
    private var extras: PlusPlayerExtras? = null
    /** Subtitle files loaded beside the video (the server's own, or found online). */
    private val extraSubs = ArrayList<PlaybackExtrasApi.ExternalSub>()
    /** A subtitle just added, to select once the player lists it. */
    private var pendingSubKey: String? = null
    /** The audio format playing, for falling back to decoding when passthrough fails. */
    private var lastAudioFormat: Format? = null

    private val extrasHost = object : PlusPlayerExtras.Host {
        override val player: ExoPlayer? get() = this@LiveTvPlayerActivity.player
        override val playerView: PlayerView get() = this@LiveTvPlayerActivity.playerView
        override val isTv: Boolean get() = this@LiveTvPlayerActivity.isTv
        override val isLive: Boolean get() = live
        override val serverSpec: JSONObject? get() = if (catchup == null) entries.getOrNull(index)?.server else null
        override fun nextTitle(): String? = if (!live && index < entries.size - 1) entries[index + 1].name else null
        override fun playNext() {
            if (!live && index < entries.size - 1) step(1)
        }
        override fun toggleControls() {
            if (controls.visibility == View.VISIBLE) hideControls() else showControls()
        }
        override fun status(msg: String, hideAfterMs: Long) = showStatus(msg, hideAfterMs)
        override fun refreshLabels() = this@LiveTvPlayerActivity.refreshLabels()
        override fun addSubtitle(sub: PlaybackExtrasApi.ExternalSub) = addExternalSubtitle(sub)
        override fun styledButton(label: String, onClick: () -> Unit): Button = button(label, onClick)
        override fun styledLabel(sizeSp: Float, bold: Boolean): TextView = label(sizeSp, bold = bold)
    }

    /** The Emby item now playing, reported to its server until it stops. */
    private var embyPlaying: JSONObject? = null
    private val embyTick = object : Runnable {
        override fun run() {
            val spec = embyPlaying ?: return
            player?.let { org.siloserver.silo.common.emby.EmbyClient.reportProgress(this@LiveTvPlayerActivity, spec, it.currentPosition, !it.isPlaying) }
            ui.postDelayed(this, 10_000)
        }
    }

    private fun embyStart(e: Entry, positionMs: Long) {
        val spec = e.emby ?: return
        embyPlaying = spec
        org.siloserver.silo.common.emby.EmbyClient.reportStart(this, spec, positionMs)
        ui.removeCallbacks(embyTick)
        ui.postDelayed(embyTick, 10_000)
    }

    /** Tells Emby where playback stopped (a resume point, or watched near the end). */
    private fun embyStop() {
        val spec = embyPlaying ?: return
        embyPlaying = null
        ui.removeCallbacks(embyTick)
        val p = player
        val pos = when {
            p == null -> 0L
            p.playbackState == Player.STATE_ENDED && p.duration > 0 -> p.duration
            else -> p.currentPosition
        }
        org.siloserver.silo.common.emby.EmbyClient.reportStopped(this, spec, pos)
    }
    private var resumePositionMs = 0L
    private var lastBackInGuide = 0L
    private var released = false
    private var pipReceiverRegistered = false
    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getStringExtra(EXTRA_PIP_ACTION)) {
                "prev" -> step(-1)
                "next" -> step(1)
                "playpause" -> player?.let { if (it.isPlaying) it.pause() else it.play() }
            }
        }
    }

    // ---------- settings ----------

    private var decoder: String
        get() = prefs.getString("decoder", "auto") ?: "auto"
        set(v) = prefs.edit().putString("decoder", v).apply()
    private var afrMode: String
        get() = prefs.getString("afr", if (isTv) "rate" else "off") ?: "off"
        set(v) = prefs.edit().putString("afr", v).apply()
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
    /** On-screen clock: off, tr, tl, br or bl (top/bottom, right/left). */
    private var clockPos: String
        get() = prefs.getString("clock", "off") ?: "off"
        set(v) = prefs.edit().putString("clock", v).apply()
    private var aspect: Int
        get() = prefs.getInt("aspect", AspectRatioFrameLayout.RESIZE_MODE_FIT)
        set(v) = prefs.edit().putInt("aspect", v).apply()

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val spec = specOf(intent)
        if (spec == null || !loadSpec(spec)) {
            finish()
            return
        }
        running = WeakReference(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.setBackgroundColor(Color.BLACK)
        previousCookieHandler = CookieHandler.getDefault()
        CookieHandler.setDefault(PluginSession.CookieBridge())
        rateMatcher.attach(this)
        modeMatcher.attach(this)
        registerPipReceiver()
        buildUi()
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
        hideSystemBars()
        playCurrent()
        restartTicker()
        startClock()
        if (gridOnStart) root.post { openGrid() } else if (guideOnStart) root.post { openGuide() }
    }

    override fun onDestroy() {
        shutDown()
        if (pipReceiverRegistered) {
            runCatching { unregisterReceiver(pipReceiver) }
            pipReceiverRegistered = false
        }
        if (running?.get() === this) running = null
        super.onDestroy()
    }

    /** Stops everything at once: Android can take seconds to destroy a finished activity. */
    private fun shutDown() {
        if (released) return
        released = true
        embyStop()
        extras?.dispose()
        scope.cancel()
        ui.removeCallbacksAndMessages(null)
        if (::playerView.isInitialized) releasePlayer()
        restoreDisplayMode()
        if (CookieHandler.getDefault() is PluginSession.CookieBridge) CookieHandler.setDefault(previousCookieHandler)
    }

    override fun finish() {
        // Release the stream now, so it never overlaps the next one.
        shutDown()
        if (running?.get() === this) running = null
        super.finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // No spec: Silo+ just brought Live TV back to the front (out of PiP).
        val spec = specOf(intent) ?: return
        // Report where the old item stopped before its list is replaced.
        embyStop()
        if (!loadSpec(spec)) return
        // A new list from the IPTV page replaces the current one in this player.
        releasePlayer()
        loadJob?.cancel()
        sleepJob?.cancel()
        sleepMinutes = 0
        ui.removeCallbacksAndMessages(null)
        epg.clear()
        epgLoading.clear()
        guideAdapter = null
        gridLoading.clear()
        sportsAdapter = null
        lastIndex = -1
        buildUi()
        setContentView(root)
        playCurrent()
        if (gridOnStart) root.post { openGrid() } else if (guideOnStart) root.post { openGuide() }
        restartTicker()
    }

    override fun onResume() {
        super.onResume()
        // Android 10+ can resume an activity while it is still in PiP.
        if (!isInPip()) {
            wasInPip = false
            hideSystemBars()
        }
    }

    override fun onStop() {
        super.onStop()
        if (released || isChangingConfigurations) return
        if (wasInPip) {
            // The picture-in-picture window was closed: end Live TV.
            shutDown()
            if (running?.get() === this) running = null
            finishAndRemoveTask()
            return
        }
        if (isInPip()) return
        // In the background: stop the stream so it doesn't hold a provider connection.
        player?.let {
            resumePositionMs = if (live) 0L else it.currentPosition
            embyStop()
            it.stop()
            stoppedInBackground = true
        }
        restoreDisplayMode()
    }

    override fun onStart() {
        super.onStart()
        if (released) return
        if (stoppedInBackground) {
            stoppedInBackground = false
            currentUrl?.let { startStream(it, currentUa, resumePositionMs) }
            entries.getOrNull(index)?.let { if (catchup == null) embyStart(it, resumePositionMs) }
        }
        afrApplied = ""
        if (measuredFps > 0f) applyFrameRate(measuredFps)
    }

    private fun specOf(i: Intent?): JSONObject? {
        val raw = i?.getStringExtra(EXTRA_SPEC) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun loadSpec(spec: JSONObject): Boolean {
        val newBase = spec.optString("base").trimEnd('/')
        val newEntries = parseEntries(spec.optJSONArray("items"))
        if (newBase.isEmpty() || newEntries.isEmpty()) return false
        base = newBase
        sportsBase = spec.optString("sports").trimEnd('/')
        entries = newEntries
        index = spec.optInt("index").coerceIn(0, entries.size - 1)
        guideOnStart = spec.optBoolean("guide")
        gridOnStart = spec.optBoolean("grid")
        rawSpec = spec
        // Silo+ Multi view can pick from this channel list later, from the menu too.
        if (newEntries.any { it.type == "live" }) MultiViewActivity.saveChannels(this, spec)
        return true
    }

    /** The list this player was opened with, for Multi view. */
    private var rawSpec: JSONObject? = null

    private fun registerPipReceiver() {
        if (pipReceiverRegistered) return
        ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(ACTION_PIP), ContextCompat.RECEIVER_NOT_EXPORTED)
        pipReceiverRegistered = true
    }

    @RequiresApi(26)
    private fun pipAction(id: String, requestCode: Int, icon: Int, title: String): RemoteAction {
        val pi = PendingIntent.getBroadcast(
            this,
            requestCode,
            Intent(ACTION_PIP).setPackage(packageName).putExtra(EXTRA_PIP_ACTION, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return RemoteAction(Icon.createWithResource(this, icon), title, title, pi)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Phone: Home while playing drops into picture-in-picture.
        if (!isTv && player?.isPlaying == true) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // No screen-fit margins in the small PiP window.
        root.post {
            applyScreenFit()
            if (guide.visibility != View.VISIBLE) playerView.layoutParams = fullVideoLp()
        }
        if (isInPictureInPictureMode) {
            wasInPip = true
            if (guide.visibility == View.VISIBLE) closeGuide()
            controls.visibility = View.GONE
            info.visibility = View.GONE
            statsView.visibility = View.GONE
            tickerScroll.visibility = View.GONE
            clockView.visibility = View.GONE
            playerView.useController = false
        } else {
            applyTickerVisibility()
            applyClock()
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
            out += Entry(
                o.optString("type", "live"), id, o.optString("name"), o.optLong("num"), o.optString("ext"),
                o.optString("resolve"), o.optString("url").takeIf { it.startsWith("http://") || it.startsWith("https://") }.orEmpty(),
                o.optLong("start"), o.optJSONObject("emby"), o.optJSONArray("subs"),
            )
        }
        return out
    }

    // ---------- UI ----------

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun pill(fill: Int, stroke: Int, radius: Int = 22) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(fill)
        setStroke(dp(2), stroke)
    }

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        plainFace?.let { typeface = it }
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

    private fun label(sizeSp: Float, color: Int = Color.WHITE, bold: Boolean = false): TextView = TextView(this).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        // The font picked in Silo+'s Themes & fonts.
        (if (bold) boldFace else plainFace)?.let { typeface = it } ?: run { if (bold) typeface = Typeface.DEFAULT_BOLD }
    }

    // ---------- Screen fit (overscan) ----------
    // Overlays (guide, full guide, sports, controls) stay inside the part of
    // the screen the TV shows; the video itself still fills the screen.
    private var fitX = 0
    private var fitY = 0

    private fun applyScreenFit() {
        org.siloserver.silo.common.plus.SiloPlusThemes.ensureLoaded(this)
        val f = if (isInPip()) 0f else org.siloserver.silo.common.plus.SiloPlusThemes.insetFraction
        val dm = resources.displayMetrics
        fitX = (dm.widthPixels * f).toInt()
        fitY = (dm.heightPixels * f).toInt()
        root.setPadding(fitX, fitY, fitX, fitY)
        root.clipToPadding = false
        root.clipChildren = false
    }

    /** Full screen for the video, reaching past the screen-fit padding. */
    private fun fullVideoLp() = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
        setMargins(-fitX, -fitY, -fitX, -fitY)
    }

    private fun contentWidth() = (root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) - root.paddingLeft - root.paddingRight
    private fun contentHeight() = (root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) - root.paddingTop - root.paddingBottom

    private val plainFace: Typeface? by lazy {
        org.siloserver.silo.common.plus.SiloPlusThemes.ensureLoaded(this)
        org.siloserver.silo.common.plus.SiloPlusThemes.typeface(this)
    }
    private val boldFace: Typeface? by lazy {
        org.siloserver.silo.common.plus.SiloPlusThemes.ensureLoaded(this)
        org.siloserver.silo.common.plus.SiloPlusThemes.typeface(this, bold = true)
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
            controllerShowTimeoutMs = 3000
            setShowPlayButtonIfPlaybackIsSuppressed(false)
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            isFocusable = false
        }
        applyScreenFit()
        root.addView(playerView, fullVideoLp())

        buildGuide()
        buildGrid()
        buildSports()

        // Channel info (top).
        info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(210, 0, 0, 0), Color.TRANSPARENT))
            setPadding(dp(if (isTv) 48 else 18), dp(if (isTv) 28 else 14), dp(24), dp(40))
            visibility = View.GONE
        }
        infoTitle = label(if (isTv) 26f else 19f, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        infoSub = label(if (isTv) 17f else 14f, Color.rgb(210, 214, 235)).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        info.addView(infoTitle)
        info.addView(infoSub)
        root.addView(info, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Stream info (top-right).
        statsView = label(if (isTv) 14f else 12f).apply {
            typeface = Typeface.MONOSPACE
            background = pill(Color.argb(200, 0, 0, 0), Color.argb(60, 255, 255, 255), 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        root.addView(statsView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(if (isTv) 96 else 72)
            rightMargin = dp(if (isTv) 48 else 16)
        })

        // On-screen clock (optional).
        clockView = label(if (isTv) 24f else 18f, bold = true).apply {
            setShadowLayer(dp(4).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            background = pill(Color.argb(120, 0, 0, 0), Color.TRANSPARENT, 12)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            visibility = View.GONE
        }
        root.addView(clockView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        applyClock()

        // Centre status (tuning, errors, number entry).
        status = label(if (isTv) 20f else 16f).apply {
            gravity = Gravity.CENTER
            background = pill(Color.argb(210, 10, 12, 26), Color.argb(60, 255, 255, 255))
            setPadding(dp(22), dp(14), dp(22), dp(14))
            visibility = View.GONE
        }
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            leftMargin = dp(32)
            rightMargin = dp(32)
        })

        // Score alerts for followed fixtures (top centre).
        alertView = label(if (isTv) 19f else 15f, bold = true).apply {
            gravity = Gravity.CENTER
            background = pill(Color.argb(235, 30, 22, 80), Color.rgb(255, 204, 77), 14)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            visibility = View.GONE
            setOnClickListener { watchAlert() }
        }
        root.addView(alertView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(if (isTv) 32 else 20)
        })

        // Sports Hub score ticker.
        ticker = label(if (isTv) 18f else 14f).apply {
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

        // Controls (bottom).
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Color.argb(230, 0, 0, 0), Color.TRANSPARENT))
            setPadding(dp(if (isTv) 48 else 12), dp(36), dp(if (isTv) 48 else 12), dp(if (isTv) 28 else 14))
            visibility = View.GONE
        }
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun add(row: LinearLayout, v: View, weight: Float = 0f) {
            val lp = LinearLayout.LayoutParams(if (weight > 0f) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
            lp.rightMargin = dp(8)
            row.addView(v, lp)
        }
        if (hasLive) {
            add(row1, button("☰ Guide") { openGuide() })
            if (sportsBase.isNotEmpty()) add(row1, button("⚽ Sports") { openSports() })
            add(row1, button("▲ Ch") { step(-1) })
            add(row1, button("▼ Ch") { step(1) })
            add(row1, button("↺ Last") { lastChannel() })
        } else if (entries.size > 1) {
            add(row1, button("◀ Prev") { step(-1) })
            add(row1, button("Next ▶") { step(1) })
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
        volumeLabel = label(if (isTv) 15f else 13f).apply { minWidth = dp(48) }
        add(row1, volumeLabel)

        audioBtn = button("") { extras?.showAudioPicker() ?: cycleAudio() }
        subsBtn = button("") { extras?.showSubtitlePicker() ?: cycleSubtitles() }
        decoderBtn = button("") { cycleDecoder() }
        afrBtn = button("") { cycleAfr() }
        scoresBtn = button("") { toggleScores() }
        formatBtn = button("") { cycleFormat() }
        aspectBtn = button("") { extras?.showZoomPicker() }
        skipModeBtn = button("") { extras?.cycleSkipMode() }
        upNextBtn = button("") { extras?.toggleUpNext() }
        sleepBtn = button("") { cycleSleep() }
        clockBtn = button("") { cycleClock() }
        add(row2, audioBtn)
        add(row2, subsBtn)
        if (!hasLive) {
            // Silo+: Infuse-style controls for films and episodes.
            add(row2, button("Chapters") { extras?.showChapters() })
            if (entries.any { it.server != null }) add(row2, button("Find subtitles") { extras?.searchSubtitles() })
            add(row2, skipModeBtn)
            if (entries.size > 1) add(row2, upNextBtn)
        }
        add(row2, decoderBtn)
        add(row2, afrBtn)
        add(row2, scoresBtn)
        if (sportsBase.isNotEmpty()) {
            add(row2, button("Scores top/bottom") {
                scoresTop = !scoresTop
                applyTickerVisibility()
            })
        }
        if (hasLive) add(row2, formatBtn)
        add(row2, aspectBtn)
        add(row2, sleepBtn)
        add(row2, clockBtn)
        add(row2, button("Multi view") {
            // Silo+: this channel plus others, or films and shows from your servers.
            val spec = rawSpec ?: return@button
            val e = entries.getOrNull(index)
            hideControls()
            MultiViewActivity.start(this, spec.toString(), e?.let { JSONObject().put("type", it.type).put("id", it.id).put("name", it.name).put("ext", it.ext).put("url", it.url).put("resolve", it.resolve) }?.toString(), format)
        })
        add(row2, button("Audio") {
            hideControls()
            SiloPlusAudio.showSettings(this) { rebuildForAudio() }
        })
        add(row2, button("Open in another app") {
            // Silo+: hand this stream to VLC, Kodi, MX Player or another installed player.
            val url = currentUrl ?: return@button
            val pos = player?.takeIf { it.isCurrentMediaItemLive != true }?.currentPosition ?: 0L
            hideControls()
            if (SiloPlusPlayer.openExternal(this, url, entries.getOrNull(index)?.name ?: "Silo+", pos)) finish()
        })
        add(row2, button("Stream info") { toggleStats() })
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

        extras?.dispose()
        extras = PlusPlayerExtras(this, extrasHost).also {
            it.attach(root)
            it.applyZoom()
        }

        root.setOnClickListener {
            when {
                guide.visibility == View.VISIBLE -> Unit
                controls.visibility == View.VISIBLE -> hideControls()
                else -> showControls()
            }
        }
        refreshLabels()
    }

    @SuppressLint("SetTextI18n")
    private fun refreshLabels() {
        decoderBtn.text = "Decoding: " + when (decoder) {
            "hw" -> "Hardware"
            "sw" -> "Software"
            else -> "Auto"
        }
        afrBtn.text = "Auto frame rate: " + when (afrMode) {
            "rate" -> "On"
            "rate_res" -> "On + resolution"
            else -> "Off"
        }
        scoresBtn.text = when {
            sportsBase.isEmpty() -> "Scores: Sports Hub not installed"
            scoresOn -> "Live scores: On"
            else -> "Live scores: Off"
        }
        scoresBtn.isEnabled = sportsBase.isNotEmpty()
        formatBtn.text = "Stream: " + if (format == "hls") "HLS" else "TS"
        aspectBtn.text = extras?.zoomLabel() ?: ("Picture: " + when (aspect) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom"
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Stretch"
            else -> "Fit"
        })
        extras?.let {
            skipModeBtn.text = it.skipLabel()
            upNextBtn.text = it.upNextLabel()
        }
        sleepBtn.text = if (sleepMinutes > 0) "Sleep: $sleepMinutes min" else "Sleep: Off"
        clockBtn.text = "Clock: " + when (clockPos) {
            "tr" -> "Top right"
            "tl" -> "Top left"
            "br" -> "Bottom right"
            "bl" -> "Bottom left"
            else -> "Off"
        }
        audioBtn.text = "Audio: " + (currentTrackLabel(C.TRACK_TYPE_AUDIO) ?: "Default")
        subsBtn.text = "Subtitles: " + (currentTrackLabel(C.TRACK_TYPE_TEXT) ?: "Off")
        volumeLabel.text = "$volume%"
        if (volumeBar.progress != volume) volumeBar.progress = volume
    }

    private val hideControlsRunnable = Runnable { hideControls() }
    private val hideInfoRunnable = Runnable { if (controls.visibility != View.VISIBLE) info.visibility = View.GONE }
    private val hideStatusRunnable = Runnable { status.visibility = View.GONE }

    private fun showControls() {
        if (isInPip() || guide.visibility == View.VISIBLE) return
        controls.visibility = View.VISIBLE
        info.visibility = View.VISIBLE
        refreshLabels()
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
        if (guide.visibility == View.VISIBLE) return
        info.visibility = View.VISIBLE
        ui.removeCallbacks(hideInfoRunnable)
        ui.postDelayed(hideInfoRunnable, 5000)
    }

    private fun showStatus(msg: String, hideAfterMs: Long = 0) {
        status.text = msg
        status.visibility = if (msg.isEmpty()) View.GONE else View.VISIBLE
        ui.removeCallbacks(hideStatusRunnable)
        if (hideAfterMs > 0) ui.postDelayed(hideStatusRunnable, hideAfterMs)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    // ---------- TV guide ----------

    /** A thin bar showing how far through its programme a channel is. */
    private class ProgressLine(context: Context) : View(context) {
        private val paint = android.graphics.Paint().apply { color = Color.rgb(124, 92, 255) }
        var fraction = -1f
            set(v) {
                if (field != v) {
                    field = v
                    invalidate()
                }
            }

        override fun onDraw(canvas: android.graphics.Canvas) {
            if (fraction >= 0f) canvas.drawRect(0f, 0f, width * fraction, height.toFloat(), paint)
        }
    }

    /** Re-binds only the rows on screen, keeping the list's scroll and selection still. */
    private fun refreshGuideRows() {
        val adapter = guideAdapter ?: return
        if (guide.visibility != View.VISIBLE) return
        val first = guideList.firstVisiblePosition
        for (i in 0 until guideList.childCount) {
            val pos = first + i
            if (pos < adapter.count) adapter.getView(pos, guideList.getChildAt(i), guideList)
        }
    }

    private inner class GuideAdapter : BaseAdapter() {
        override fun getCount(): Int = entries.size
        override fun getItem(position: Int): Any = entries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        @SuppressLint("SetTextI18n")
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@LiveTvPlayerActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                addView(label(if (isTv) 19f else 16f, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(label(if (isTv) 15f else 13f, Color.rgb(190, 196, 224)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(
                    ProgressLine(this@LiveTvPlayerActivity),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(5) },
                )
            }
            val e = entries[position]
            val title = row.getChildAt(0) as TextView
            val sub = row.getChildAt(1) as TextView
            val bar = row.getChildAt(2) as ProgressLine
            title.text = (if (e.num > 0) "${e.num}   " else "") + e.name + (if (e.id in archiveIds) "   ⟲" else "") + if (position == index) "   ●" else ""
            title.setTextColor(if (position == index) Color.rgb(255, 204, 77) else Color.WHITE)
            val now = nowProg(e.id)
            val next = nextProg(e.id)
            sub.text = when {
                now != null -> now.title + (next?.let { "   ·   ${hm(it.start)} ${it.title}" } ?: "")
                epgLoading.contains(e.id) || !epg.containsKey(e.id) -> "…"
                else -> "No guide information"
            }
            // Progress through the current programme (drawn, not laid out:
            // changing a row's layout on every refresh made the guide stutter).
            bar.fraction = now?.let { if (it.stop > it.start) ((nowSec() - it.start).toFloat() / (it.stop - it.start)).coerceIn(0f, 1f) else 0f } ?: -1f
            return row
        }
    }

    @SuppressLint("SetTextI18n")
    private fun buildGuide() {
        guide = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(250, 7, 9, 18))
            visibility = View.GONE
            setPadding(dp(if (isTv) 40 else 12), dp(if (isTv) 28 else 12), dp(if (isTv) 24 else 12), dp(if (isTv) 24 else 12))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(label(if (isTv) 28f else 20f, bold = true).apply { text = "TV Guide" }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        guideClock = label(if (isTv) 20f else 15f, Color.rgb(190, 196, 224))
        header.addView(guideClock)
        guide.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        // Buttons the remote reaches by pressing Up from the top of the list.
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun tool(text: String, onClick: () -> Unit) = tools.addView(
            button(text, onClick).apply { nextFocusDownId = View.NO_ID },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) },
        )
        tool("▦ Full guide") { openGrid() }
        tool("⟲ Catch-up") { openCatchupPicker(guideList.selectedItemPosition.takeIf { it >= 0 } ?: index) }
        if (sportsBase.isNotEmpty()) tool("⚽ Sports on TV") { openSports() }
        // Rename, reorder, hide and move channels (admins; saved on the Silo server).
        tool("✎ Edit channels") {
            PluginAppsActivity.startChannelEditor(this)
            finish()
        }
        guide.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(tools)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) },
        )
        guide.addView(
            label(if (isTv) 14f else 12f, Color.rgb(150, 156, 190)).apply {
                text = if (isTv) "OK: watch   ·   Hold OK or Menu on a ⟲ channel: catch-up   ·   Right: full guide" + (if (sportsBase.isNotEmpty()) "   ·   Left: sports" else "") + "   ·   Up: more   ·   Back twice: leave" else "Tap a channel to watch it · press and hold a ⟲ channel for catch-up"
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) },
        )
        guideList = ListView(this).apply {
            divider = ColorDrawable(Color.argb(40, 255, 255, 255))
            dividerHeight = 1
            selector = pill(Color.argb(200, 44, 36, 96), Color.rgb(124, 92, 255), 12)
            isFocusable = true
            itemsCanFocus = false
            choiceMode = AbsListView.CHOICE_MODE_NONE
            onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, position, _ ->
                openCatchupPicker(position)
                true
            }
            onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
                if (position != index) {
                    lastIndex = index
                    index = position
                    playCurrent()
                }
                closeGuide()
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    // Wait until the remote stops for a moment, so holding
                    // Down scrolls smoothly instead of reloading every row.
                    pendingGuidePos = position
                    ui.removeCallbacks(guideSettle)
                    ui.postDelayed(guideSettle, 160)
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                        ui.removeCallbacks(guideSettle)
                        pendingGuidePos = if (selectedItemPosition >= 0) selectedItemPosition else firstVisiblePosition
                        ui.postDelayed(guideSettle, 160)
                    }
                }
                override fun onScroll(view: AbsListView?, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) = Unit
            })
        }
        guide.addView(guideList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(guide, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Programme details, shown under the small video window.
        guideDetail = label(if (isTv) 16f else 13f, Color.rgb(220, 224, 240)).apply {
            visibility = View.GONE
            setPadding(dp(4), dp(10), dp(4), dp(4))
            maxLines = if (isTv) 9 else 4
            ellipsize = TextUtils.TruncateAt.END
        }
        root.addView(guideDetail, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** Back (or the Guide key) from full screen: guide on the left, the channel carries on in a small window. */
    private fun openGuide() {
        if (!hasLive || isInPip()) return
        hideControls()
        info.visibility = View.GONE
        statsView.visibility = View.GONE
        val w = contentWidth()
        val h = contentHeight()
        val gap = dp(if (isTv) 32 else 12)
        val videoLp: FrameLayout.LayoutParams
        val guideLp: FrameLayout.LayoutParams
        val detailLp: FrameLayout.LayoutParams
        if (w >= h) {
            val videoW = (w * 0.40f).toInt()
            val videoH = videoW * 9 / 16
            videoLp = FrameLayout.LayoutParams(videoW, videoH, Gravity.TOP or Gravity.END).apply {
                topMargin = gap
                rightMargin = gap
            }
            guideLp = FrameLayout.LayoutParams(w - videoW - gap * 2, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
            detailLp = FrameLayout.LayoutParams(videoW, (h - videoH - gap * 2).coerceAtLeast(dp(80)), Gravity.TOP or Gravity.END).apply {
                topMargin = gap + videoH
                rightMargin = gap
            }
        } else {
            val videoH = w * 9 / 16
            videoLp = FrameLayout.LayoutParams(w, videoH, Gravity.TOP)
            detailLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(96), Gravity.TOP).apply {
                topMargin = videoH
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
            guideLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (h - videoH - dp(96)).coerceAtLeast(dp(200)), Gravity.BOTTOM)
        }
        guide.layoutParams = guideLp
        guideDetail.layoutParams = detailLp
        guide.visibility = View.VISIBLE
        guideDetail.visibility = View.VISIBLE
        tickerScroll.visibility = View.GONE
        clockView.visibility = View.GONE
        // The video sits in its window above the guide's background.
        playerView.layoutParams = videoLp
        playerView.bringToFront()
        guideDetail.bringToFront()
        status.bringToFront()
        if (guideAdapter == null) {
            guideAdapter = GuideAdapter()
            guideList.adapter = guideAdapter
        } else {
            guideAdapter?.notifyDataSetChanged()
        }
        guideList.requestFocus()
        guideList.setSelection(index)
        showGuideDetail(index)
        loadGuideEpg(index)
    }

    private fun closeGuide() {
        if (::gridWrap.isInitialized) gridWrap.visibility = View.GONE
        guide.visibility = View.GONE
        guideDetail.visibility = View.GONE
        // Full screen again. Raise the overlays above the video rather than
        // re-adding the video view, which would recreate its surface.
        playerView.layoutParams = fullVideoLp()
        info.bringToFront()
        statsView.bringToFront()
        tickerScroll.bringToFront()
        clockView.bringToFront()
        controls.bringToFront()
        status.bringToFront()
        applyTickerVisibility()
        applyClock()
        root.requestFocus()
        flashInfo()
    }

    private fun showGuideDetail(position: Int) {
        val e = entries.getOrNull(position) ?: return
        val list = epg[e.id].orEmpty().filter { it.stop == 0L || it.stop > nowSec() }
        val sb = StringBuilder()
        sb.append(if (e.num > 0) "${e.num}  " else "").append(e.name)
        if (list.isEmpty()) {
            sb.append(if (epg.containsKey(e.id)) "\nNo guide information" else "\nLoading guide…")
        } else {
            list.take(4).forEachIndexed { i, p ->
                sb.append("\n\n")
                sb.append(if (i == 0 && p.start <= nowSec()) "Now  " else "${hm(p.start)}  ")
                sb.append(p.title)
                if (i == 0 && p.desc.isNotBlank()) sb.append("\n").append(p.desc)
            }
        }
        if (e.id in archiveIds) {
            sb.append("\n\n⟲ Catch-up: ").append(if (isTv) "hold OK or press Menu" else "press and hold the channel").append(" to watch earlier programmes")
        }
        val text = sb.toString()
        if (guideDetail.text.toString() != text) guideDetail.text = text
    }

    private fun loadGuideEpg(position: Int) {
        val from = (position - 10).coerceAtLeast(0)
        val to = (position + 30).coerceAtMost(entries.size)
        if (from >= to) return
        val ids = (from until to).map { entries[it].id }.filter { !epg.containsKey(it) && !epgLoading.contains(it) }.take(60)
        if (ids.isEmpty()) return
        epgLoading.addAll(ids)
        scope.launch {
            val r = runCatching { PluginSession.getJson("$base/api/epg?ids=${enc(ids.joinToString(","))}") }.getOrNull()
            val map = r?.optJSONObject("epg")
            r?.optJSONArray("archive")?.let { a -> for (k in 0 until a.length()) archiveIds += a.optString(k) }
            for (id in ids) {
                epg[id] = parseProgs(map?.optJSONArray(id))
                epgLoading.remove(id)
            }
            refreshGuideRows()
            if (guide.visibility == View.VISIBLE) {
                val sel = guideList.selectedItemPosition
                showGuideDetail(if (sel >= 0) sel else index)
            }
            entries.getOrNull(index)?.let { if (it.id in ids) updateInfoSub(it) }
        }
    }

    // ---------- Full guide grid and catch-up ----------

    private fun buildGrid() {
        gridWrap = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(252, 6, 18, 38))
            visibility = View.GONE
            isClickable = true
        }
        gridDetail = label(if (isTv) 14f else 12f, Color.rgb(206, 230, 252)).apply {
            setPadding(dp(if (isTv) 24 else 10), dp(if (isTv) 12 else 6), dp(10), dp(4))
            maxLines = if (isTv) 5 else 3
            ellipsize = TextUtils.TruncateAt.END
        }
        grid = GuideGridView(this, isTv).apply {
            onNeedRows = { from, to -> loadGridRows(from, to) }
            onFocus = { row, prog -> showGridDetail(row, prog) }
            onPick = { row, prog -> pickFromGrid(row, prog) }
        }
        gridWrap.addView(gridDetail)
        gridWrap.addView(grid)
        root.addView(gridWrap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** The full guide: every channel against time, with catch-up for recorded programmes. */
    private fun openGrid() {
        if (!hasLive || isInPip()) return
        if (guide.visibility != View.VISIBLE) openGuide()
        val w = contentWidth()
        val h = contentHeight()
        val gap = dp(if (isTv) 14 else 6)
        val videoLp: FrameLayout.LayoutParams
        val topH: Int
        if (w >= h) {
            val videoW = (w * 0.25f).toInt()
            val videoH = videoW * 9 / 16
            topH = videoH + gap * 2
            videoLp = FrameLayout.LayoutParams(videoW, videoH, Gravity.TOP or Gravity.END).apply {
                topMargin = gap
                rightMargin = gap
            }
            gridDetail.layoutParams = FrameLayout.LayoutParams(w - videoW - gap * 2, topH, Gravity.TOP or Gravity.START)
        } else {
            val videoH = w * 9 / 16
            val detailH = dp(72)
            topH = videoH + detailH
            videoLp = FrameLayout.LayoutParams(w, videoH, Gravity.TOP)
            gridDetail.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, detailH, Gravity.TOP).apply { topMargin = videoH }
        }
        grid.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h - topH, Gravity.BOTTOM)
        gridWrap.visibility = View.VISIBLE
        gridWrap.bringToFront()
        playerView.layoutParams = videoLp
        playerView.bringToFront()
        status.bringToFront()
        val start = guideList.selectedItemPosition.takeIf { it >= 0 } ?: index
        grid.setChannels(entries.map { GuideGridView.Channel(it.id, it.name, it.num) }, GRID_PAST_HOURS, GRID_AHEAD_HOURS, start)
        grid.playingRow = index
        grid.requestFocus()
        grid.post { if (gridVisible) grid.requestFocus() }
    }

    /** Back from the grid: the channel list again. */
    private fun closeGrid() {
        gridWrap.visibility = View.GONE
        openGuide()
    }

    private fun loadGridRows(from: Int, to: Int) {
        val ids = (from until to).mapNotNull { entries.getOrNull(it) }
            .filter { it.type == "live" && !grid.hasProgrammes(it.id) && !gridLoading.contains(it.id) }
            .map { it.id }
        if (ids.isEmpty()) return
        gridLoading.addAll(ids)
        for (chunk in ids.chunked(40)) {
            scope.launch {
                val q = enc(chunk.joinToString(","))
                val r = runCatching { PluginSession.getJson("$base/api/guide?ids=$q&past=$GRID_PAST_HOURS&ahead=$GRID_AHEAD_HOURS") }.getOrNull()
                val map = r?.optJSONObject("guide")
                r?.optJSONObject("archive_days")?.keys()?.forEach { archiveIds += it }
                // Older plugin versions have no full guide: show now and next.
                val fallback = if (map == null) runCatching { PluginSession.getJson("$base/api/epg?ids=$q") }.getOrNull()?.optJSONObject("epg") else null
                for (id in chunk) {
                    val arr = map?.optJSONArray(id) ?: fallback?.optJSONArray(id)
                    val list = ArrayList<GuideGridView.Programme>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            list += GuideGridView.Programme(o.optString("title"), o.optString("desc"), o.optLong("start"), o.optLong("stop"), o.optBoolean("archive"))
                        }
                    }
                    gridLoading.remove(id)
                    if (list.any { it.archive }) archiveIds += id
                    grid.archiveIds = archiveIds
                    grid.setProgrammes(id, list)
                }
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showGridDetail(row: Int, p: GuideGridView.Programme?) {
        val e = entries.getOrNull(row) ?: return
        val now = nowSec()
        val sb = StringBuilder()
        sb.append(if (e.num > 0) "${e.num}  " else "").append(e.name)
        if (p == null) {
            sb.append(if (grid.hasProgrammes(e.id)) "\nNo guide information here · OK: watch live" else "\nLoading guide…")
        } else {
            sb.append("\n").append(p.title)
            sb.append("\n").append(hm(p.start)).append(" – ").append(hm(p.stop)).append("   ·   ")
            sb.append(
                when {
                    p.start <= now && p.stop > now -> "On now · OK: watch live"
                    p.stop <= now && p.archive -> "Catch-up · OK: watch from the start"
                    p.stop <= now -> "Finished · no catch-up"
                    else -> "Starts " + relativeStart(p.start)
                },
            )
            if (p.desc.isNotBlank()) sb.append("\n").append(p.desc)
        }
        gridDetail.text = sb.toString()
    }

    private fun relativeStart(start: Long): String {
        val mins = ((start - nowSec()) / 60).coerceAtLeast(0)
        return if (mins < 60) "in $mins min" else "at ${hm(start)}"
    }

    private fun pickFromGrid(row: Int, p: GuideGridView.Programme?) {
        val now = nowSec()
        when {
            p == null || (p.start <= now && p.stop > now) -> {
                if (row != index || catchup != null) {
                    if (row != index) lastIndex = index
                    index = row
                    playCurrent()
                }
                closeGuide()
            }
            p.stop <= now && p.archive -> {
                playCatchup(row, p)
                closeGuide()
            }
            p.stop <= now -> Toast.makeText(this, "This channel didn't record that programme", Toast.LENGTH_SHORT).show()
            else -> Toast.makeText(this, "${p.title} starts ${relativeStart(p.start)}", Toast.LENGTH_SHORT).show()
        }
    }

    /** Plays a recorded programme from the start (the panel's timeshift). */
    @SuppressLint("SetTextI18n")
    private fun playCatchup(row: Int, p: GuideGridView.Programme) {
        val e = entries.getOrNull(row) ?: return
        if (row != index) {
            lastIndex = index
            index = row
        }
        catchup = p
        catchupAlt = null
        retries = 0
        decoderName = ""
        resetFrameRate()
        infoTitle.text = "Catch-up · ${p.title}"
        infoSub.text = (if (e.num > 0) "${e.num} · " else "") + e.name + "   ·   ${hm(p.start)} – ${hm(p.stop)}   ·   Channel up/down: back to live"
        flashInfo()
        showStatus("Loading catch-up…")
        playerView.useController = false
        loadJob?.cancel()
        loadJob = scope.launch {
            val r = try {
                PluginSession.getJson("$base/api/play?type=catchup&id=${enc(e.id)}&start=${p.start}&stop=${p.stop}")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                showStatus("Can't play catch-up: ${t.message}")
                return@launch
            }
            val ua = r.optString("user_agent").ifBlank { null }
            val hls = r.optString("link_hls")
            val ts = r.optString("link")
            // HLS can seek; some panels only offer TS, so keep it as the fallback.
            val first = when {
                hls.isNotBlank() && format != "ts" -> hls
                ts.isNotBlank() -> ts
                hls.isNotBlank() -> hls
                else -> null
            }
            if (first == null) {
                val proxied = r.optString("hls")
                if (proxied.isBlank()) {
                    showStatus("Catch-up isn't available for this programme.")
                    return@launch
                }
                startStream(absolute(proxied), null, 0L)
                return@launch
            }
            catchupAlt = listOf(hls, ts).firstOrNull { it.isNotBlank() && it != first }
            startStream(first, ua, 0L)
        }
    }

    /** Recorded programmes on one channel, newest first: pick one to watch from the start. */
    private fun openCatchupPicker(position: Int) {
        val e = entries.getOrNull(position) ?: return
        if (e.type != "live") return
        showStatus("Finding recordings…")
        scope.launch {
            val r = runCatching { PluginSession.getJson("$base/api/guide?ids=${enc(e.id)}&past=${CATCHUP_PAST_HOURS}&ahead=1") }.getOrNull()
            showStatus("")
            val arr = r?.optJSONObject("guide")?.optJSONArray(e.id)
            val now = nowSec()
            val recorded = ArrayList<GuideGridView.Programme>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val p = GuideGridView.Programme(o.optString("title"), o.optString("desc"), o.optLong("start"), o.optLong("stop"), o.optBoolean("archive"))
                    if (p.archive && p.stop <= now) recorded += p
                }
            }
            if (recorded.isNotEmpty()) archiveIds += e.id
            guideAdapter?.notifyDataSetChanged()
            if (recorded.isEmpty()) {
                val msg = if (r == null) "Couldn't load recordings. Update the Xtream plugin to 1.3 or later." else "${e.name} has no catch-up recordings"
                Toast.makeText(this@LiveTvPlayerActivity, msg, Toast.LENGTH_LONG).show()
                return@launch
            }
            recorded.sortByDescending { it.start }
            val dayFmt = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault())
            val today = dayFmt.format(Date())
            val labels = recorded.map { p ->
                val day = dayFmt.format(Date(p.start * 1000)).let { if (it == today) "Today" else it }
                "$day  ${hm(p.start)}   ${p.title}"
            }
            android.app.AlertDialog.Builder(this@LiveTvPlayerActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("⟲ Catch-up · ${e.name}")
                .setItems(labels.toTypedArray()) { _, which ->
                    playCatchup(position, recorded[which])
                    closeGuide()
                }
                .show()
        }
    }

    // ---------- Sports on TV ----------

    private inner class SportsAdapter : BaseAdapter() {
        override fun getCount(): Int = sportsEvents.size
        override fun getItem(position: Int): Any = sportsEvents[position]
        override fun getItemId(position: Int): Long = position.toLong()

        @SuppressLint("SetTextI18n")
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@LiveTvPlayerActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                addView(label(if (isTv) 18f else 15f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                addView(label(if (isTv) 14f else 12f, Color.rgb(190, 196, 224)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                addView(label(if (isTv) 14f else 12f, Color.rgb(110, 231, 214)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            }
            val ev = sportsEvents[position]
            (row.getChildAt(0) as TextView).text = (if (followed.containsKey(ev.id)) "🔔 " else "") + ev.line
            (row.getChildAt(1) as TextView).text = ev.meta
            val ch = sportsMatches[ev.id]
            (row.getChildAt(2) as TextView).text = when {
                ch == null -> "Finding channels…"
                ch.isEmpty() -> "No channel found in your guide"
                else -> "On: " + ch.take(3).joinToString(", ") { it.optString("name") } + if (ch.size > 3) " +${ch.size - 3}" else ""
            }
            return row
        }
    }

    private fun buildSports() {
        sportsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(245, 7, 9, 18))
            visibility = View.GONE
            isClickable = true
            setPadding(dp(if (isTv) 32 else 12), dp(if (isTv) 24 else 12), dp(if (isTv) 24 else 12), dp(12))
        }
        sportsPanel.addView(label(if (isTv) 26f else 20f, bold = true).apply { text = "Sports on TV" })
        sportsNote = label(if (isTv) 14f else 12f, Color.rgb(150, 156, 190)).apply {
            text = "Live and upcoming fixtures, and the channels showing them"
        }
        sportsPanel.addView(sportsNote, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        sportsList = ListView(this).apply {
            divider = ColorDrawable(Color.argb(40, 255, 255, 255))
            dividerHeight = 1
            selector = pill(Color.argb(200, 44, 36, 96), Color.rgb(124, 92, 255), 12)
            isFocusable = true
            itemsCanFocus = false
            onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ -> sportsEvents.getOrNull(position)?.let { chooseForEvent(it) } }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = matchAround(position)
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) matchAround(firstVisiblePosition)
                }
                override fun onScroll(view: AbsListView?, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) = Unit
            })
        }
        sportsPanel.addView(sportsList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(sportsPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** The sports panel: on the right on a wide screen, the video carrying on beside it. */
    private fun openSports() {
        if (sportsBase.isEmpty() || isInPip()) return
        hideControls()
        val w = contentWidth()
        val h = contentHeight()
        sportsPanel.layoutParams = if (w >= h) {
            FrameLayout.LayoutParams((w * 0.46f).toInt(), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END)
        } else {
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (h * 0.62f).toInt(), Gravity.BOTTOM)
        }
        sportsPanel.visibility = View.VISIBLE
        sportsPanel.bringToFront()
        status.bringToFront()
        alertView.bringToFront()
        if (sportsAdapter == null) {
            sportsAdapter = SportsAdapter()
            sportsList.adapter = sportsAdapter
        }
        sportsList.requestFocus()
        loadSports()
    }

    private fun closeSports() {
        sportsPanel.visibility = View.GONE
        if (guide.visibility == View.VISIBLE) {
            if (gridVisible) grid.requestFocus() else guideList.requestFocus()
        } else {
            root.requestFocus()
        }
    }

    private fun parseSportEvent(o: JSONObject): SportEvent? {
        val id = o.optString("id").ifBlank { return null }
        val state = o.optString("state")
        val start = runCatching { java.time.OffsetDateTime.parse(o.optString("start")).toEpochSecond() }.getOrDefault(0L)
        val league = o.optString("league_short").ifBlank { o.optString("league_name") }
        val comps = o.optJSONArray("competitors")
        val teams = ArrayList<JSONObject>()
        if (comps != null) for (i in 0 until comps.length()) comps.optJSONObject(i)?.let { teams += it }
        val q = StringBuilder()
        val line: String
        var score = ""
        if (o.optString("kind") == "team" && teams.size == 2) {
            val home = teams.firstOrNull { it.optBoolean("home") } ?: teams[0]
            val away = teams.first { it !== home }
            fun nm(t: JSONObject) = t.optString("short").ifBlank { t.optString("name") }
            fun alts(t: JSONObject) = listOf(t.optString("name"), t.optString("short")).filter { it.isNotBlank() }.distinct().joinToString("|")
            line = if (state == "pre") "${nm(home)} v ${nm(away)}" else "${nm(home)} ${home.optString("score")}–${away.optString("score")} ${nm(away)}"
            score = home.optString("score") + "-" + away.optString("score")
            q.append("a=").append(enc(alts(home))).append("&b=").append(enc(alts(away)))
        } else {
            val name = o.optString("name")
            line = name
            val any = listOf(name, name.substringBefore(':').trim()).filter { it.length >= 3 }.distinct().joinToString("|")
            q.append("any=").append(enc(any))
        }
        val tv = o.optString("tv").split(',', '/', '|', ';').map { it.trim() }.filter { it.length >= 3 }.joinToString("|")
        if (tv.isNotEmpty()) q.append("&tv=").append(enc(tv))
        q.append("&start=").append(start)
        val status = o.optString("status")
        val meta = when (state) {
            "in" -> "● LIVE" + (if (status.isNotBlank()) " $status" else "") + " · $league"
            "post" -> "Finished · $league"
            else -> hm(start) + (if (start - nowSec() > 20 * 3600) " tomorrow" else "") + " · $league"
        }
        return SportEvent(id, o.optString("league"), line, meta, state, start, q.toString(), score)
    }

    private suspend fun sportsLeagues(): String {
        val cat = runCatching { PluginSession.getJson("$sportsBase/api/catalog") }.getOrNull()
        val arr = cat?.optJSONObject("defaults")?.optJSONArray("leagues")
        val list = ArrayList<String>()
        if (arr != null) for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { list += it }
        if (list.isEmpty()) list += DEFAULT_LEAGUES
        return list.take(20).joinToString(",")
    }

    private suspend fun fetchSportEvents(): List<SportEvent>? {
        val leagues = sportsLeagues()
        val day = java.time.LocalDate.now()
        val r = runCatching {
            PluginSession.getJson("$sportsBase/api/events?leagues=${enc(leagues)}&from=$day&to=${day.plusDays(1)}")
        }.getOrNull() ?: return null
        val arr = r.optJSONArray("events") ?: return emptyList()
        val out = ArrayList<SportEvent>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { parseSportEvent(it) }?.let { out += it }
        return out
    }

    private fun loadSports() {
        sportsJob?.cancel()
        if (sportsEvents.isEmpty()) sportsNote.text = "Loading fixtures…"
        sportsJob = scope.launch {
            val all = fetchSportEvents()
            if (all == null) {
                sportsNote.text = "Sports Hub didn't answer. Check it's installed and running."
                return@launch
            }
            val now = nowSec()
            // Live first, then what starts in the next 18 hours.
            sportsEvents = all.filter { it.state == "in" || (it.state == "pre" && it.start in (now - 3600)..(now + 18 * 3600)) }
                .sortedWith(compareBy<SportEvent>({ if (it.state == "in") 0 else 1 }, { it.start }))
            sportsNote.text = if (sportsEvents.isEmpty()) "Nothing live or coming up soon in your Sports Hub leagues"
            else "OK: pick a channel, or follow a match for score alerts"
            sportsAdapter?.notifyDataSetChanged()
            matchAround(sportsList.firstVisiblePosition.coerceAtLeast(0))
        }
    }

    /** Looks up channels for the fixtures around a position, a few at a time. */
    private fun matchAround(position: Int) {
        val from = (position - 2).coerceAtLeast(0)
        val to = (position + 10).coerceAtMost(sportsEvents.size)
        for (i in from until to) {
            val ev = sportsEvents[i]
            if (sportsMatches.containsKey(ev.id) || !sportsMatching.add(ev.id)) continue
            scope.launch {
                val r = runCatching { PluginSession.getJson("$base/api/match?${ev.query}") }.getOrNull()
                val arr = r?.optJSONArray("channels")
                val list = ArrayList<JSONObject>()
                if (arr != null) for (k in 0 until arr.length()) arr.optJSONObject(k)?.let { list += it }
                sportsMatches[ev.id] = list
                sportsMatching.remove(ev.id)
                sportsAdapter?.notifyDataSetChanged()
            }
        }
    }

    private fun chooseForEvent(ev: SportEvent) {
        val channels = sportsMatches[ev.id].orEmpty()
        val labels = ArrayList<String>()
        channels.forEach { c ->
            val title = c.optString("title")
            labels += (if (c.optLong("num") > 0) "${c.optLong("num")}  " else "") + c.optString("name") + if (title.isNotBlank()) "  —  $title" else ""
        }
        val following = followed.containsKey(ev.id)
        if (ev.state != "post") labels += if (following) "🔕 Stop score alerts" else "🔔 Alert me when the score changes"
        if (labels.isEmpty()) {
            Toast.makeText(this, if (sportsMatches.containsKey(ev.id)) "No channel in your guide is showing this" else "Still looking for channels…", Toast.LENGTH_SHORT).show()
            return
        }
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(ev.line)
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < channels.size) {
                    playMatchedChannel(channels[which])
                    closeSports()
                    if (guide.visibility == View.VISIBLE) closeGuide()
                } else if (following) {
                    followed.remove(ev.id)
                    sportsAdapter?.notifyDataSetChanged()
                    if (followed.isEmpty()) followJob?.cancel()
                } else {
                    followed[ev.id] = ev
                    sportsAdapter?.notifyDataSetChanged()
                    startFollowing()
                    Toast.makeText(this, "You'll get an alert here when the score changes", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    /** Plays a channel the match search found, adding it to the list if it's from another category. */
    private fun playMatchedChannel(c: JSONObject) {
        val id = c.optString("id")
        if (id.isBlank()) return
        var i = entries.indexOfFirst { it.type == "live" && it.id == id }
        if (i < 0) {
            entries = entries + Entry("live", id, c.optString("name"), c.optLong("num"), "")
            i = entries.size - 1
            guideAdapter?.notifyDataSetChanged()
        }
        if (i != index || catchup != null) {
            if (i != index) lastIndex = index
            index = i
            playCurrent()
        }
    }

    /** Polls followed fixtures and shows an alert when a score or state changes. */
    private fun startFollowing() {
        if (followJob?.isActive == true) return
        followJob = scope.launch {
            while (isActive && followed.isNotEmpty()) {
                delay(30_000)
                val all = fetchSportEvents() ?: continue
                for (ev in all) {
                    val old = followed[ev.id] ?: continue
                    val scoreChanged = ev.state == "in" && ev.score.isNotBlank() && ev.score != old.score
                    val started = old.state == "pre" && ev.state == "in"
                    val ended = ev.state == "post"
                    followed[ev.id] = ev
                    if (ended) followed.remove(ev.id)
                    if (scoreChanged || started || ended) {
                        val head = when {
                            ended -> "Full time"
                            started -> "Kick-off"
                            else -> "Score update"
                        }
                        showAlert("$head · ${ev.line}", if (ended) null else sportsMatches[ev.id]?.firstOrNull())
                    }
                }
                sportsAdapter?.notifyDataSetChanged()
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showAlert(text: String, channel: JSONObject?) {
        alertChannel = channel
        val watching = channel != null && entries.getOrNull(index)?.id == channel.optString("id") && catchup == null
        alertView.text = text + if (channel != null && !watching) "\n" + (if (isTv) "OK" else "Tap") + ": watch on ${channel.optString("name")}" else ""
        if (watching) alertChannel = null
        alertView.visibility = View.VISIBLE
        alertView.bringToFront()
        ui.removeCallbacks(hideAlertRunnable)
        ui.postDelayed(hideAlertRunnable, 12_000)
    }

    private val hideAlertRunnable = Runnable {
        alertView.visibility = View.GONE
        alertChannel = null
    }

    private fun watchAlert() {
        val c = alertChannel ?: return
        hideAlertRunnable.run()
        playMatchedChannel(c)
    }

    private fun parseProgs(arr: JSONArray?): List<Prog> {
        if (arr == null) return emptyList()
        val out = ArrayList<Prog>()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            out += Prog(p.optString("title"), p.optString("desc"), p.optLong("start"), p.optLong("stop"))
        }
        return out.sortedBy { it.start }
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000
    private fun nowProg(id: String): Prog? {
        val t = nowSec()
        return epg[id]?.firstOrNull { it.start <= t && (it.stop == 0L || it.stop > t) }
    }
    private fun nextProg(id: String): Prog? {
        val t = nowSec()
        return epg[id]?.firstOrNull { it.start > t }
    }
    private fun hm(sec: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(sec * 1000))

    private fun startClock() {
        scope.launch {
            while (isActive) {
                guideClock.text = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
                refreshGuideRows()
                val statsOn = statsView.visibility == View.VISIBLE
                if (statsOn) updateStats()
                applyClock()
                delay(if (statsOn) 1000L else 10_000L)
            }
        }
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
        resetFrameRate()
        currentUrl?.let { startStream(it, currentUa, if (live) 0L else pos) }
    }

    private fun cycleAfr() {
        afrMode = when (afrMode) {
            "off" -> "rate"
            "rate" -> "rate_res"
            else -> "off"
        }
        refreshLabels()
        restoreDisplayMode()
        if (afrMode != "off" && measuredFps > 0f) applyFrameRate(measuredFps)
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

    private fun cycleSleep() {
        sleepMinutes = when (sleepMinutes) {
            0 -> 30
            30 -> 60
            60 -> 90
            90 -> 120
            else -> 0
        }
        refreshLabels()
        sleepJob?.cancel()
        if (sleepMinutes > 0) {
            val minutes = sleepMinutes
            sleepJob = scope.launch {
                delay(minutes * 60_000L - 60_000L)
                showStatus("Live TV turns off in 1 minute (sleep timer)", 10_000)
                delay(60_000L)
                finish()
            }
        }
    }

    private fun cycleClock() {
        clockPos = when (clockPos) {
            "off" -> "tr"
            "tr" -> "tl"
            "tl" -> "br"
            "br" -> "bl"
            else -> "off"
        }
        refreshLabels()
        applyClock()
    }

    private fun applyClock() {
        if (!::clockView.isInitialized) return
        val pos = clockPos
        val show = pos != "off" && !isInPip() && (!::guide.isInitialized || guide.visibility != View.VISIBLE)
        clockView.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        clockView.text = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        val vertical = if (pos.startsWith("t")) Gravity.TOP else Gravity.BOTTOM
        val horizontal = if (pos.endsWith("r")) Gravity.END else Gravity.START
        val lp = clockView.layoutParams as FrameLayout.LayoutParams
        lp.gravity = vertical or horizontal
        val edge = dp(if (isTv) 40 else 14)
        lp.leftMargin = edge
        lp.rightMargin = edge
        lp.topMargin = edge
        // Keep clear of a bottom score ticker.
        lp.bottomMargin = edge + if (vertical == Gravity.BOTTOM && ::tickerScroll.isInitialized && tickerScroll.visibility == View.VISIBLE) dp(if (isTv) 40 else 30) else 0
        clockView.layoutParams = lp
    }

    private fun toggleStats() {
        statsView.visibility = if (statsView.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        updateStats()
    }

    private fun updateStats() {
        val p = player ?: return
        val v = p.videoFormat
        val a = p.audioFormat
        val fps = when {
            v != null && v.frameRate > 0f -> v.frameRate
            measuredFps > 0f -> measuredFps
            else -> 0f
        }
        val lines = ArrayList<String>()
        if (v != null) {
            lines += "Video   ${v.width}×${v.height}" + (if (fps > 0f) "  ${String.format(Locale.US, "%.2f", fps)} fps" else "")
            lines += "Codec   ${v.codecs ?: v.sampleMimeType ?: "?"}"
        }
        if (decoderName.isNotEmpty()) {
            val sw = decoderName.startsWith("c2.android.") || decoderName.startsWith("OMX.google.")
            lines += "Decoder $decoderName (${if (sw) "software" else "hardware"})"
        }
        if (a != null) lines += "Audio   ${a.codecs ?: a.sampleMimeType ?: "?"}  ${a.channelCount}ch  ${a.sampleRate} Hz"
        val br = v?.let { if (it.bitrate > 0) it.bitrate else it.peakBitrate }?.takeIf { it > 0 }
        if (br != null) lines += "Bitrate ${br / 1000} kb/s"
        if (Build.VERSION.SDK_INT >= 30) {
            display?.mode?.let { lines += "Display ${it.physicalWidth}×${it.physicalHeight} @ ${String.format(Locale.US, "%.2f", it.refreshRate)} Hz" }
        }
        lines += "Buffer  ${(p.bufferedPosition - p.currentPosition).coerceAtLeast(0) / 1000} s"
        statsView.text = lines.joinToString("\n")
    }

    private fun enterPip() {
        if (sportsVisible) closeSports()
        if (Build.VERSION.SDK_INT < 26) return
        if (guide.visibility == View.VISIBLE) closeGuide()
        val size = player?.videoSize
        val ratio = if (size != null && size.width > 0 && size.height > 0) {
            val r = size.width.toFloat() / size.height
            if (r in 0.42f..2.38f) Rational(size.width, size.height) else Rational(16, 9)
        } else {
            Rational(16, 9)
        }
        val actions = ArrayList<RemoteAction>()
        if (entries.size > 1) actions += pipAction("prev", 1, android.R.drawable.ic_media_previous, if (hasLive) "Previous channel" else "Previous")
        if (!live) actions += pipAction("playpause", 2, android.R.drawable.ic_media_pause, "Play / pause")
        if (entries.size > 1) actions += pipAction("next", 3, android.R.drawable.ic_media_next, if (hasLive) "Next channel" else "Next")
        runCatching {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(ratio).setActions(actions).build())
        }
    }

    // ---------- tracks ----------

    private fun trackLabel(f: Format): String {
        val lang = f.language?.takeIf { it.isNotBlank() && it != "und" }?.let { code ->
            Locale(code).displayLanguage.ifBlank { code }
        }
        val parts = listOfNotNull(f.label?.takeIf { it.isNotBlank() }, lang).distinct()
        return if (parts.isNotEmpty()) parts.joinToString(" · ") else if (f.channelCount > 0) "${f.channelCount}ch" else "Track"
    }

    private fun currentTrackLabel(type: Int): String? {
        val p = player ?: return null
        if (type == C.TRACK_TYPE_TEXT && p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return null
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) if (g.isTrackSelected(i)) return trackLabel(g.getTrackFormat(i))
        }
        return null
    }

    private fun tracksOf(type: Int): List<Pair<Tracks.Group, Int>> {
        val p = player ?: return emptyList()
        val out = ArrayList<Pair<Tracks.Group, Int>>()
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) if (g.isTrackSupported(i)) out += Pair(g, i)
        }
        return out
    }

    private fun cycleAudio() {
        val p = player ?: return
        val list = tracksOf(C.TRACK_TYPE_AUDIO)
        if (list.size < 2) {
            showStatus("Only one audio track on this stream", 1500)
            return
        }
        val cur = list.indexOfFirst { it.first.isTrackSelected(it.second) }
        val pick = list[(cur + 1) % list.size]
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second))
            .build()
        ui.postDelayed({ refreshLabels() }, 300)
    }

    private fun cycleSubtitles() {
        val p = player ?: return
        val list = tracksOf(C.TRACK_TYPE_TEXT)
        if (list.isEmpty()) {
            showStatus("No subtitles on this stream", 1500)
            return
        }
        val textOff = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val cur = if (textOff) -1 else list.indexOfFirst { it.first.isTrackSelected(it.second) }
        val next = cur + 1
        val builder = p.trackSelectionParameters.buildUpon()
        if (next >= list.size) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            val pick = list[next]
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            builder.setOverrideForType(TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second))
        }
        p.trackSelectionParameters = builder.build()
        ui.postDelayed({ refreshLabels() }, 300)
    }

    // ---------- auto frame rate ----------

    private fun resetFrameRate() {
        frameCount = 0
        measuredFps = 0f
    }

    /** Runs on the playback thread for each video frame: estimate fps from frame timestamps. */
    private fun onFrame(presentationTimeUs: Long) {
        if (measuredFps > 0f) return
        val n = frameCount
        if (n < frameTimes.size) {
            frameTimes[n] = presentationTimeUs
            frameCount = n + 1
            return
        }
        val deltas = ArrayList<Long>(frameTimes.size)
        for (i in 1 until frameTimes.size) {
            val d = frameTimes[i] - frameTimes[i - 1]
            if (d in 5_000L..100_000L) deltas += d
        }
        if (deltas.size < 20) {
            frameCount = 0
            return
        }
        deltas.sort()
        val median = deltas[deltas.size / 2]
        val fps = snapFps(1_000_000f / median)
        measuredFps = fps
        ui.post { applyFrameRate(fps) }
    }

    private fun snapFps(raw: Float): Float {
        val common = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)
        var best = raw
        var bestDiff = Float.MAX_VALUE
        for (c in common) {
            val d = abs(c - raw)
            if (d < bestDiff) {
                bestDiff = d
                best = c
            }
        }
        return if (bestDiff < 0.6f) best else raw
    }

    private fun applyFrameRate(fps: Float) {
        if (fps <= 0f || afrMode == "off" || isInPip()) return
        val size = player?.videoSize
        val key = "$afrMode:${(fps * 1000).toInt()}:${size?.width}x${size?.height}"
        if (key == afrApplied) return
        afrApplied = key
        if (afrMode == "rate_res" && size != null && size.width > 0 && size.height > 0) {
            modeMatcher.applyForMedia(size.width, size.height, fps)
        } else {
            rateMatcher.applyForFrameRate(fps)
        }
        settleAfterSwitch()
    }

    /**
     * Silo+: hold playback while the TV and receiver change frame rate, so HD
     * audio (DTS-HD, TrueHD, E-AC3) isn't sent into a link that's re-syncing.
     */
    private fun settleAfterSwitch() {
        val wait = SiloPlusAudio.settleMs(this)
        val p = player ?: return
        if (wait <= 0 || !p.playWhenReady) return
        p.pause()
        showStatus("Matching frame rate…", wait.toLong())
        val token = ++settleToken
        ui.postDelayed({
            if (token == settleToken && player === p && !isFinishing) p.play()
        }, wait.toLong())
    }

    private var settleToken = 0

    /** Silo+: rebuild the player so new audio settings apply, keeping the position. */
    private fun rebuildForAudio() {
        val url = currentUrl ?: return
        val p = player
        val live = p?.isCurrentMediaItemLive == true
        val pos = p?.currentPosition ?: 0L
        releasePlayer()
        startStream(url, currentUa, if (live) 0L else pos)
    }

    private fun restoreDisplayMode() {
        afrApplied = ""
        runCatching { rateMatcher.restore() }
        runCatching { modeMatcher.restore() }
    }

    // ---------- playback ----------

    private fun step(delta: Int) {
        if (entries.size < 2) return
        lastIndex = index
        index = (index + delta + entries.size) % entries.size
        playCurrent()
    }

    private fun lastChannel() {
        if (lastIndex < 0 || lastIndex >= entries.size || lastIndex == index) {
            showStatus("No previous channel yet", 1500)
            return
        }
        val back = lastIndex
        lastIndex = index
        index = back
        playCurrent()
    }

    private fun jumpToNumber(n: Long) {
        val i = entries.indexOfFirst { it.num == n }
        if (i >= 0) {
            if (i != index) {
                lastIndex = index
                index = i
                playCurrent()
            }
        } else {
            showStatus("No channel $n in this list", 2000)
        }
    }

    private fun playCurrent() {
        val e = entries.getOrNull(index) ?: return
        embyStop()
        extras?.reset()
        extraSubs.clear()
        pendingSubKey = null
        catchup = null
        catchupAlt = null
        retries = 0
        decoderName = ""
        resetFrameRate()
        infoTitle.text = (if (e.num > 0 && e.type == "live") "${e.num} · " else "") + e.name
        infoSub.text = ""
        flashInfo()
        showStatus(if (e.type == "live") "Tuning…" else "Loading…")
        playerView.useController = false
        loadJob?.cancel()
        if (e.url.isNotEmpty() || e.resolve.isNotEmpty()) {
            playFile(e)
            return
        }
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
                e.type == "live" -> absolute(r.optString("hls"))
                else -> null
            }
            if (url.isNullOrBlank()) {
                showStatus("This file can only play on the IPTV page. Ask your Silo admin to allow direct links.")
                return@launch
            }
            startStream(url, if (direct.isNotBlank()) ua else null, 0L)
            if (e.type == "live") {
                if (epg.containsKey(e.id)) updateInfoSub(e) else loadGuideEpg(index)
                // For the "Live TV · Recently watched" row on Home.
                val icon = r.optString("icon").takeIf { it.isNotBlank() }?.let { absolute(it) }
                val b = base
                val sp = sportsBase
                scope.launch { runCatching { LiveTvRecents.record(this@LiveTvPlayerActivity, b, sp, e.id, e.name, e.num, icon) } }
            }
        }
    }

    /** A file from another plugin page (debrid): resolve its link, then play it. */
    private fun playFile(e: Entry) {
        loadJob = scope.launch {
            val url = if (e.url.isNotEmpty()) {
                e.url
            } else {
                val r = try {
                    PluginSession.getJson(absolute(e.resolve))
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    showStatus("Can't play ${e.name}: ${t.message}")
                    return@launch
                }
                // The original file: this player handles MKV, HEVC and every track.
                listOf("url", "link", "hls", "browser").map { r.optString(it) }
                    .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
            }
            if (url.isNullOrBlank()) {
                showStatus("No playable link for ${e.name}")
                return@launch
            }
            if (entries.size > 1) infoSub.text = "${index + 1} of ${entries.size}"
            // Silo+: skip markers, chapters and the server's subtitle files, before the stream starts.
            e.server?.let { spec ->
                val x = withTimeoutOrNull(5_000) { runCatching { PlaybackExtrasApi.load(this@LiveTvPlayerActivity, spec) }.getOrNull() }
                if (x != null) {
                    extras?.setExtras(x)
                    extraSubs.clear()
                    extraSubs.addAll(x.subs)
                }
            }
            // Network shares: subtitle files found next to the video.
            e.subs?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("url").takeIf { it.startsWith("http") } ?: continue
                    extraSubs += PlaybackExtrasApi.ExternalSub(
                        u, o.optString("mime").ifBlank { MimeTypes.APPLICATION_SUBRIP }, o.optString("language").ifBlank { null },
                        o.optString("label").ifBlank { "Subtitles" }, key = "side:$i",
                    )
                }
            }
            startStream(url, null, e.startMs)
            embyStart(e, e.startMs)
        }
    }

    private fun updateInfoSub(e: Entry) {
        val now = nowProg(e.id)
        val next = nextProg(e.id)
        infoSub.text = listOfNotNull(now?.let { "Now: ${it.title}" }, next?.let { "Next ${hm(it.start)}: ${it.title}" }).joinToString("   ·   ")
    }

    private fun absolute(path: String): String =
        if (path.startsWith("http://") || path.startsWith("https://")) path else "$base/${path.trimStart('/')}"

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun buildPlayer(): ExoPlayer {
        val mode = decoder
        // Silo+ audio: passthrough per format, delay, Fire TV DTS-HD handling.
        val delay = DelayAudioProcessor().apply { setDelayMs(SiloPlusAudio.delayMs(this@LiveTvPlayerActivity)) }
        val renderers = SiloPlusAudio.renderersFactory(this, delay)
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
        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .build()
        p.volume = volume / 100f
        p.playWhenReady = true
        p.setVideoFrameMetadataListener { presentationTimeUs, _, _, _ -> onFrame(presentationTimeUs) }
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                this@LiveTvPlayerActivity.decoderName = decoderName
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                lastAudioFormat = format
            }
        })
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> if (status.visibility != View.VISIBLE) showStatus("Buffering…")
                    Player.STATE_READY -> {
                        retries = 0
                        // Network shares keep resume points here and need the length to know when it's watched.
                        embyPlaying?.let { if (it.optString("kind") == org.siloserver.silo.common.plus.shares.ShareResume.KIND && p.duration > 0) it.put("duration", p.duration) }
                        showStatus("")
                        if (controls.visibility != View.VISIBLE) {
                            playerView.hideController()
                            playerView.useController = false
                        }
                    }
                    Player.STATE_ENDED -> when {
                        // The recording finished: back to the channel, live.
                        catchup != null -> playCurrent()
                        !live && index < entries.size - 1 -> step(1)
                        live -> restartStream()
                    }
                    else -> Unit
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                // A format that states its frame rate needs no measuring.
                val stated = p.videoFormat?.frameRate ?: 0f
                if (stated > 0f && measuredFps == 0f) measuredFps = snapFps(stated)
                if (measuredFps > 0f) applyFrameRate(measuredFps)
                extras?.applyZoom()
            }

            override fun onTracksChanged(tracks: Tracks) {
                selectPendingSubtitle(tracks)
                if (controls.visibility == View.VISIBLE) refreshLabels()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    p.seekToDefaultPosition()
                    p.prepare()
                    return
                }
                // Silo+: the TV or receiver refused the passthrough audio: decode it here instead, as Infuse does.
                if ((error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED) &&
                    SiloPlusAudio.fallBackToDecoding(this@LiveTvPlayerActivity, lastAudioFormat)
                ) {
                    showStatus("Passthrough failed for this audio, so Silo+ is decoding it instead", 4000)
                    rebuildForAudio()
                    return
                }
                // Catch-up: if the panel won't serve this format, try the other one.
                val alt = catchupAlt
                if (catchup != null && alt != null) {
                    catchupAlt = null
                    startStream(alt, currentUa, 0L)
                    return
                }
                // Live streams drop now and then: keep reconnecting, backing off.
                val maxRetries = if (live) 6 else 2
                if (retries < maxRetries) {
                    val wait = RETRY_WAITS_MS[retries.coerceAtMost(RETRY_WAITS_MS.size - 1)]
                    retries++
                    showStatus("Reconnecting… ($retries)")
                    ui.postDelayed({ restartStream() }, wait)
                    return
                }
                val decoderHint = if (error.errorCode in 4001..4005) " Try a different decoding mode." else ""
                showStatus("This stream won't play (${error.errorCodeName}).$decoderHint")
            }
        })
        return p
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
        val builder = MediaItem.Builder().setUri(url)
        if (url.substringBefore('?').endsWith(".m3u8")) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        if (extraSubs.isNotEmpty()) {
            builder.setSubtitleConfigurations(
                extraSubs.map { s ->
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
                        .setMimeType(s.mime)
                        .setLanguage(s.language)
                        .setLabel(s.label)
                        .setId(s.key)
                        .build()
                },
            )
        }
        p.setMediaItem(builder.build(), if (positionMs > 0) positionMs else C.TIME_UNSET)
        p.prepare()
        p.play()
    }

    /** Loads [sub] beside the video at the same position and selects it once it shows up. */
    private fun addExternalSubtitle(sub: PlaybackExtrasApi.ExternalSub) {
        val url = currentUrl ?: return
        extraSubs.removeAll { it.key == sub.key }
        extraSubs += sub
        pendingSubKey = sub.key
        val pos = player?.currentPosition ?: 0L
        startStream(url, currentUa, pos)
    }

    private fun selectPendingSubtitle(tracks: Tracks) {
        val key = pendingSubKey ?: return
        val p = player ?: return
        val label = extraSubs.firstOrNull { it.key == key }?.label
        val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.length > 0 }
        if (text.isEmpty()) return
        val g = text.firstOrNull { it.getTrackFormat(0).id?.contains(key) == true }
            ?: text.firstOrNull { label != null && it.getTrackFormat(0).label == label }
            ?: text.last()
        pendingSubKey = null
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
            .build()
    }

    private fun restartStream() {
        val url = currentUrl ?: return
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
        resetFrameRate()
        startStream(url, currentUa, 0L)
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    // ---------- sports ticker ----------

    private fun applyTickerVisibility() {
        val show = scoresOn && sportsBase.isNotEmpty() && !isInPip() && ticker.text.isNotEmpty() && guide.visibility != View.VISIBLE
        tickerScroll.visibility = if (show) View.VISIBLE else View.GONE
        val lp = tickerScroll.layoutParams as FrameLayout.LayoutParams
        lp.gravity = if (scoresTop) Gravity.TOP else Gravity.BOTTOM
        tickerScroll.layoutParams = lp
        applyClock()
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
                            val item = items.optJSONObject(i) ?: continue
                            val league = item.optString("league")
                            val txt = item.optString("text")
                            val isLive = item.optString("state") == "live"
                            if (txt.isNotBlank()) parts += (if (isLive) "● " else "") + (if (league.isNotBlank()) "$league  " else "") + txt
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
        if (code == KeyEvent.KEYCODE_GUIDE) {
            when {
                gridVisible -> closeGuide()
                guide.visibility == View.VISIBLE -> openGrid()
                else -> openGuide()
            }
            return true
        }
        // The grid takes the remote's keys straight, whatever holds focus
        // (the small video or the channel list behind it could keep it).
        if (gridVisible) {
            if (code != KeyEvent.KEYCODE_BACK && grid.handleKey(code, event)) return true
            return super.dispatchKeyEvent(event)
        }
        if (sportsVisible) return super.dispatchKeyEvent(event)
        val inList = guide.visibility == View.VISIBLE && guideList.hasFocus()
        if (inList && code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            openGrid()
            return true
        }
        if (inList && code == KeyEvent.KEYCODE_DPAD_LEFT && sportsBase.isNotEmpty()) {
            openSports()
            return true
        }
        if (inList && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_PROG_YELLOW)) {
            openCatchupPicker(guideList.selectedItemPosition.takeIf { it >= 0 } ?: index)
            return true
        }
        // A score alert on screen: OK switches to the match.
        if (::alertView.isInitialized && alertView.visibility == View.VISIBLE && alertChannel != null && guide.visibility != View.VISIBLE &&
            (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)
        ) {
            watchAlert()
            return true
        }
        if (code == KeyEvent.KEYCODE_LAST_CHANNEL) {
            lastChannel()
            return true
        }
        // The guide list handles its own D-pad.
        if (guide.visibility == View.VISIBLE) return super.dispatchKeyEvent(event)
        if (controls.visibility == View.VISIBLE) {
            pokeControls()
            return super.dispatchKeyEvent(event)
        }
        // Silo+: OK on a Skip Intro button or the Up Next card.
        if (extras?.handleKey(event) == true) return true
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9 && live) {
            digits = (digits + (code - KeyEvent.KEYCODE_0)).takeLast(5)
            showStatus(digits)
            ui.removeCallbacks(digitsRunnable)
            ui.postDelayed(digitsRunnable, 1500)
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (entries.size > 1) {
                step(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (entries.size > 1) {
                step(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val p = player
                if (live) changeVolume(volume - 5) else if (p != null) p.seekTo((p.currentPosition - 10_000).coerceAtLeast(0))
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val p = player
                if (live) changeVolume(volume + 5) else if (p != null) p.seekTo(p.currentPosition + 30_000)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                val p = player
                if (p != null) {
                    if (p.isPlaying) p.pause() else p.play()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                showControls()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Back: closes the controls if open; on live TV, full screen goes to the
     * TV guide (the channel keeps playing in a small window), and Back from
     * the guide leaves Live TV.
     */
    private fun handleBack() {
        when {
            controls.visibility == View.VISIBLE -> hideControls()
            extras?.handleBack() == true -> Unit
            sportsVisible -> closeSports()
            gridVisible -> closeGrid()
            guide.visibility == View.VISIBLE -> {
                // First Back explains, a second one within a few seconds leaves.
                val now = System.currentTimeMillis()
                if (now - lastBackInGuide < 3000) {
                    finish()
                } else {
                    lastBackInGuide = now
                    Toast.makeText(this, "Press Back again to leave Live TV", Toast.LENGTH_SHORT).show()
                }
            }
            hasLive && !isInPip() -> openGuide()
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
        private val DEFAULT_LEAGUES = listOf(
            "soccer/eng.1", "soccer/uefa.champions", "mma/ufc", "golf/pga",
            "racing/f1", "football/nfl", "basketball/nba", "tsdb/Darts",
        )
        private const val GRID_PAST_HOURS = 24
        private const val CATCHUP_PAST_HOURS = 24 * 7
        private const val GRID_AHEAD_HOURS = 12
        private val RETRY_WAITS_MS = longArrayOf(1500, 3000, 5000, 8000, 15_000, 30_000)
        private const val ACTION_PIP = "org.siloserver.silo.plugins.LIVE_TV_PIP"
        private const val EXTRA_PIP_ACTION = "action"

        /** The open player, if any: there is only ever one (singleTask). */
        @Volatile private var running: WeakReference<LiveTvPlayerActivity>? = null

        /** Brings an open player back to full screen (out of PiP). False if none is open. */
        fun resumeIfRunning(context: Context): Boolean {
            val a = running?.get() ?: return false
            if (a.isFinishing || a.released) return false
            context.startActivity(Intent(context, LiveTvPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        }

        /** An intent that opens the player with [spec] (for widgets and shortcuts). */
        fun intent(context: Context, spec: String): Intent =
            Intent(context, LiveTvPlayerActivity::class.java)
                .putExtra(EXTRA_SPEC, spec)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** Starts the player with the JSON spec the plugin page sends. */
        fun start(context: Context, spec: String) {
            context.startActivity(
                Intent(context, LiveTvPlayerActivity::class.java)
                    .putExtra(EXTRA_SPEC, spec)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
