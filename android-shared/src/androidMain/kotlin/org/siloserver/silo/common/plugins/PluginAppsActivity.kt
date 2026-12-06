package org.siloserver.silo.common.plugins

import androidx.compose.ui.graphics.toArgb
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.window.OnBackInvokedDispatcher
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.koin.java.KoinJavaComponent

/**
 * Opens the server's plugin pages (Apps) inside the app.
 *
 * Lists every enabled plugin route the server marks navigable for users
 * (`GET /api/v2/settings/plugins`, the list the web sidebar's Apps section
 * uses) and shows the chosen one in a WebView. Sign-in is the server's own
 * plugin launch handoff: `POST /api/v2/auth/plugin-launch` returns the
 * `silo_plugin_access` cookie scoped to the plugin-content path, which goes
 * into the WebView's cookie jar. The server renews that cookie while the page
 * keeps making requests, and every open of this screen launches again.
 *
 * Shared by the phone and TV apps. Built from plain views so it works the
 * same with a touchscreen and a D-pad.
 */
class PluginAppsActivity : Activity() {

    private data class PluginApp(val label: String, val path: String, val category: String)

    private val scope = MainScope()
    private lateinit var root: FrameLayout
    private lateinit var listPanel: LinearLayout
    private lateinit var listItems: LinearLayout
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private var webView: WebView? = null
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var apps: List<PluginApp> = emptyList()

    /** Set when opened for one plugin (Live TV): Back then leaves straight away. */
    private val target: String? by lazy { intent.getStringExtra(EXTRA_TARGET) }
    private val hash: String by lazy { intent.getStringExtra(EXTRA_HASH).orEmpty() }
    private var direct = false

    /** The Sports Hub plugin's route, for the player's score overlay. */
    private var sportsPath: String = ""
    private var serverBase: String = ""

    /**
     * What plugin pages can call as `window.SiloPlus`: the IPTV page hands
     * channels, movies and episodes to the native player through it.
     */
    inner class Bridge {
        @JavascriptInterface
        fun version(): Int = 1

        @JavascriptInterface
        fun sportsBase(): String = if (sportsPath.isEmpty() || serverBase.isEmpty()) "" else serverBase + sportsPath

        /**
         * The page's favourite live channels, as a JSON array of
         * {id, name, num}, so Live TV's Favourites can open them directly.
         */
        @JavascriptInterface
        fun favourites(base: String, json: String) {
            // Only the Xtream page on this server can set them.
            if (origin.isEmpty() || !base.startsWith(origin)) return
            val arr = runCatching { org.json.JSONArray(json) }.getOrNull() ?: return
            val items = org.json.JSONArray()
            for (i in 0 until minOf(arr.length(), 1000)) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.opt("id")?.toString().orEmpty()
                if (id.isEmpty()) continue
                items.put(JSONObject().put("type", "live").put("id", id).put("name", o.optString("name")).put("num", o.optLong("num")))
            }
            MultiViewActivity.saveFavourites(this@PluginAppsActivity, base.trimEnd('/'), items)
        }

        @JavascriptInterface
        fun play(spec: String) {
            val o = runCatching { JSONObject(spec) }.getOrNull() ?: return
            if (!o.has("sports")) o.put("sports", sportsBase())
            runOnUiThread { LiveTvPlayerActivity.start(this@PluginAppsActivity, o.toString()) }
        }
    }
    private var origin: String = ""
    private val isTv by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    }

    private val client: HttpClient by lazy { KoinJavaComponent.get<HttpClient>(HttpClient::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        org.siloserver.silo.common.plus.SiloPlusThemes.ensureLoaded(this)
        window.decorView.setBackgroundColor(BG)
        buildList()
        setContentView(root)
        // Silo+ screen fit (overscan) on TV, as set in Themes & fonts.
        if (isTv) {
            org.siloserver.silo.common.plus.SiloPlusThemes.ensureLoaded(this)
            val f = org.siloserver.silo.common.plus.SiloPlusThemes.insetFraction
            val dm = resources.displayMetrics
            root.setPadding((dm.widthPixels * f).toInt(), (dm.heightPixels * f).toInt(), (dm.widthPixels * f).toInt(), (dm.heightPixels * f).toInt())
        }
        if (Build.VERSION.SDK_INT >= 33) {
            // Targeting Android 16, the system no longer calls onBackPressed.
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
        load()
    }

    override fun onDestroy() {
        scope.cancel()
        webView?.apply {
            stopLoading()
            loadUrl("about:blank")
            destroy()
        }
        webView = null
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        webView?.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
    }

    // ---------- list ----------

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildList() {
        root = FrameLayout(this)
        root.setBackgroundColor(BG)
        val pad = if (isTv) dp(48) else dp(20)
        listPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val title = TextView(this).apply {
            text = if (intent.getStringExtra(EXTRA_TARGET) != null) "Live TV" else "Apps"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 32f else 26f)
            typeface = Typeface.DEFAULT_BOLD
        }
        status = TextView(this).apply {
            setTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 18f else 15f)
            setPadding(0, dp(8), 0, dp(16))
        }
        spinner = ProgressBar(this).apply { isIndeterminate = true }
        listItems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listPanel.addView(title)
        listPanel.addView(status)
        listPanel.addView(spinner, LinearLayout.LayoutParams(dp(40), dp(40)))
        listPanel.addView(listItems)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(listPanel)
        }
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun showStatus(text: String, busy: Boolean) {
        status.text = text
        status.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        spinner.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun rowBackground(): StateListDrawable {
        fun shape(fill: Int, stroke: Int) = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(fill)
            setStroke(dp(2), stroke)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(ROW_FOCUSED, ACCENT))
            addState(intArrayOf(android.R.attr.state_pressed), shape(ROW_FOCUSED, ACCENT))
            addState(intArrayOf(), shape(ROW, ROW))
        }
    }

    private fun renderApps() {
        listItems.removeAllViews()
        var first: View? = null
        for (app in apps) {
            val b = Button(this).apply {
                text = if (app.category.isNotEmpty()) "${app.label}\n${app.category.substringAfterLast('/')}" else app.label
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 22f else 17f)
                background = rowBackground()
                stateListAnimator = null
                setPadding(dp(20), dp(14), dp(20), dp(14))
                isFocusable = true
                isFocusableInTouchMode = isTv
                setOnClickListener { open(app) }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(10)
            if (isTv) lp.width = dp(640)
            listItems.addView(b, lp)
            if (first == null) first = b
        }
        first?.requestFocus()
    }

    private fun load() {
        showStatus("Loading your apps…", true)
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { fetchApps() } }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val list = result.getOrNull()
            when {
                list == null -> showStatus("Couldn't load apps from your Silo server: ${result.exceptionOrNull()?.message ?: "unknown error"}", false)
                list.isEmpty() -> showStatus("Your Silo server has no plugin pages to show. Plugins that add a page to Silo's menu appear here.", false)
                else -> {
                    apps = list
                    val wanted = target
                    val match = wanted?.let { t -> list.firstOrNull { it.path.endsWith(t) } }
                    when {
                        match != null -> {
                            direct = true
                            showStatus("", false)
                            renderApps()
                            open(match)
                        }
                        wanted != null -> {
                            showStatus("Live TV needs the Xtream IPTV plugin on your Silo server. Install it in Silo under Admin → Plugins. Other apps:", false)
                            renderApps()
                        }
                        else -> {
                            showStatus(if (list.size == 1) "" else "Pick an app", false)
                            renderApps()
                            // A lone app opens straight away; Back then leaves the screen.
                            if (list.size == 1) open(list[0])
                        }
                    }
                }
            }
        }
    }

    private suspend fun fetchApps(): List<PluginApp> {
        val res = client.get("/api/v2/settings/plugins")
        if (!res.status.isSuccess()) throw IllegalStateException("HTTP ${res.status.value}")
        val body = JSONObject(res.bodyAsText())
        val items = body.optJSONArray("items") ?: body.optJSONArray("installations") ?: return emptyList()
        val out = mutableListOf<PluginApp>()
        for (i in 0 until items.length()) {
            val inst = items.optJSONObject(i) ?: continue
            val id = inst.opt("id")?.toString().orEmpty()
            if (id.isEmpty()) continue
            val routes = inst.optJSONArray("routes") ?: continue
            for (j in 0 until routes.length()) {
                val r = routes.optJSONObject(j) ?: continue
                if (!r.optBoolean("navigable") || r.optString("navigation_kind") != "user") continue
                var path = r.optString("path")
                if (path.endsWith("/*")) path = path.dropLast(2)
                val label = r.optString("navigation_label").ifBlank { inst.optString("plugin_id") }
                if (path == "/sports") sportsPath = "/api/v2/plugin-content/plugins/$id$path"
                out += PluginApp(label, "/api/v2/plugin-content/plugins/$id$path", inst.optString("category"))
            }
        }
        return out.sortedBy { it.label.lowercase() }
    }

    /** Signs the WebView in with the plugin launch cookie and returns the server's base URL. */
    private suspend fun launchCookie(): String {
        val res = client.post("/api/v2/auth/plugin-launch")
        if (!res.status.isSuccess()) {
            val msg = runCatching { JSONObject(res.bodyAsText()).optString("detail") }.getOrNull().orEmpty()
            throw IllegalStateException(msg.ifBlank { "the server refused (HTTP ${res.status.value})" })
        }
        val reqUrl = res.call.request.url.toString()
        val base = reqUrl.substringBefore("/api/v2/auth/plugin-launch").trimEnd('/')
        val cookies = res.headers.getAll(HttpHeaders.SetCookie).orEmpty()
        if (cookies.isEmpty()) throw IllegalStateException("the server didn't send a sign-in cookie")
        withContext(Dispatchers.Main) {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            for (c in cookies) cm.setCookie(base, c)
            cm.flush()
        }
        return base
    }

    // ---------- web ----------

    private fun open(app: PluginApp) {
        showStatus("Opening ${app.label}…", true)
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { launchCookie() } }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val base = result.getOrNull()
            if (base == null) {
                showStatus("Couldn't sign in to ${app.label}: ${result.exceptionOrNull()?.message}", false)
                return@launch
            }
            origin = Uri.parse(base).let { "${it.scheme}://${it.authority}" }
            serverBase = base
            showStatus(if (apps.size > 1) "Pick an app" else "", false)
            val wv = webView ?: createWebView().also { webView = it }
            wv.visibility = View.VISIBLE
            // The hash opens a part of the page, e.g. #edit for the channel editor (only the target app).
            wv.loadUrl(base + app.path + if (target != null && app.path.endsWith(target!!)) hash else "")
            wv.requestFocus()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val wv = WebView(this)
        wv.setBackgroundColor(BG)
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            // Lets plugin pages adapt: "SiloApp/tv" or "SiloApp/phone".
            userAgentString = "$userAgentString SiloApp/${if (isTv) "tv" else "phone"}"
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
        wv.addJavascriptInterface(Bridge(), "SiloPlus")
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                injectCustomCss(view)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                val scheme = url.scheme.orEmpty()
                if ((scheme == "http" || scheme == "https") && "${url.scheme}://${url.authority}" == origin) return false
                openExternally(url)
                return true
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                exitFullscreen()
                fullscreenView = view
                fullscreenCallback = callback
                view.setBackgroundColor(Color.BLACK)
                root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                view.requestFocus()
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }
        }
        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ -> download(url, userAgent, contentDisposition, mimeType) }
        // Keep the screen on while something plays in the page.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return wv
    }

    /** Silo+ (phone): the chosen theme's colours and the custom CSS from Settings → Themes & CSS. */
    private fun injectCustomCss(view: WebView) {
        val css = getSharedPreferences("silo_plus_theme", Context.MODE_PRIVATE).getString("plugin_css", "").orEmpty()
        if (css.isBlank()) return
        val js = "(function(){var s=document.getElementById('silo-plus-css');" +
            "if(!s){s=document.createElement('style');s.id='silo-plus-css';(document.head||document.documentElement).appendChild(s);}" +
            "s.textContent=" + JSONObject.quote(css) + ";})();"
        view.evaluateJavascript(js, null)
    }

    private fun exitFullscreen() {
        val v = fullscreenView ?: return
        root.removeView(v)
        fullscreenView = null
        fullscreenCallback?.onCustomViewHidden()
        fullscreenCallback = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        webView?.requestFocus()
    }

    private fun openExternally(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            val what = if (uri.scheme == "vlc") "VLC isn't installed on this device." else "No app on this device can open that link."
            Toast.makeText(this, what, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, "That link can't be opened here.", Toast.LENGTH_LONG).show()
        }
    }

    private fun download(url: String, userAgent: String, contentDisposition: String?, mimeType: String?) {
        try {
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val req = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setMimeType(mimeType)
                .addRequestHeader("User-Agent", userAgent)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            Toast.makeText(this, "Downloading $name", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            openExternally(Uri.parse(url))
        }
    }

    // ---------- back ----------

    private fun closeWeb() {
        webView?.let {
            it.stopLoading()
            it.loadUrl("about:blank")
            it.clearHistory()
            it.visibility = View.GONE
        }
        listItems.getChildAt(0)?.requestFocus()
    }

    private fun handleBack() {
        val wv = webView
        when {
            fullscreenView != null -> exitFullscreen()
            wv != null && wv.visibility == View.VISIBLE && wv.canGoBack() -> wv.goBack()
            wv != null && wv.visibility == View.VISIBLE && apps.size > 1 && !direct -> closeWeb()
            else -> finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Some remotes and keyboards send ESCAPE for Back.
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) handleBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    companion object {
        // Silo+: the list follows the theme picked in Themes & fonts.
        private val theme get() = org.siloserver.silo.common.plus.SiloPlusThemes.p
        private val BG get() = theme.page.toArgb()
        private val ROW get() = theme.surfaceElevated.toArgb()
        private val ROW_FOCUSED get() = androidx.core.graphics.ColorUtils.blendARGB(theme.surfaceElevated.toArgb(), theme.primary.toArgb(), 0.35f)
        private val ACCENT get() = theme.primary.toArgb()
        private val MUTED get() = theme.secondaryText.toArgb()

        private const val EXTRA_TARGET = "org.siloserver.silo.plugins.TARGET"
        private const val EXTRA_HASH = "org.siloserver.silo.plugins.HASH"

        /** The Xtream IPTV plugin's page route. */
        private const val LIVE_TV_ROUTE = "/xtream"

        fun start(context: Context) {
            context.startActivity(Intent(context, PluginAppsActivity::class.java))
        }

        /** Opens the Xtream IPTV page's channel editor. */
        fun startChannelEditor(context: Context) {
            context.startActivity(
                Intent(context, PluginAppsActivity::class.java)
                    .putExtra(EXTRA_TARGET, LIVE_TV_ROUTE)
                    .putExtra(EXTRA_HASH, "#edit")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }

        /** Live TV › Recently watched: your last channels, with the guide open. */
        fun startLiveTvRecent(context: Context) {
            val latest = runCatching { LiveTvRecents.recent(context) }.getOrDefault(emptyList()).firstOrNull()
            val spec = latest?.let { LiveTvRecents.specFor(context, it.id, true) }
            if (spec != null) LiveTvPlayerActivity.start(context, spec) else startLiveTv(context)
        }

        /** Live TV › Favourites: your favourite channels; the page's Favourites tab until Silo+ has them. */
        fun startLiveTvFavourites(context: Context) {
            val spec = MultiViewActivity.favouritesSpec(context)
            if (spec != null) {
                LiveTvPlayerActivity.start(context, spec)
                return
            }
            context.startActivity(
                Intent(context, PluginAppsActivity::class.java)
                    .putExtra(EXTRA_TARGET, LIVE_TV_ROUTE)
                    .putExtra(EXTRA_HASH, "#fav")
                    .apply { if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
            )
        }

        /** Live TV › IPTV page: the Xtream plugin's own page (categories, playlists, channel editor, IPTV panel). */
        fun startLiveTvPage(context: Context) {
            context.startActivity(
                Intent(context, PluginAppsActivity::class.java)
                    .putExtra(EXTRA_TARGET, LIVE_TV_ROUTE)
                    .apply { if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
            )
        }

        /** Live TV › TV guide: the full guide for your channel list. */
        fun startLiveTvGuide(context: Context) {
            val spec = MultiViewActivity.liveTvSpec(context, grid = true)
            if (spec != null) LiveTvPlayerActivity.start(context, spec) else startLiveTv(context)
        }

        /** Opens the Xtream IPTV plugin's page directly (the Live TV tab). */
        fun startLiveTv(context: Context) {
            // A channel already playing (full screen or in PiP) comes back to the front.
            if (LiveTvPlayerActivity.resumeIfRunning(context)) return
            // Silo+: straight into Live TV (the last channel list, the last
            // channel, with the TV guide open). The plugin page only opens the
            // first time, before there is a list; it stays under Apps.
            val spec = MultiViewActivity.liveTvSpec(context)
            if (spec != null) {
                LiveTvPlayerActivity.start(context, spec)
                return
            }
            context.startActivity(Intent(context, PluginAppsActivity::class.java).putExtra(EXTRA_TARGET, LIVE_TV_ROUTE))
        }
    }
}
