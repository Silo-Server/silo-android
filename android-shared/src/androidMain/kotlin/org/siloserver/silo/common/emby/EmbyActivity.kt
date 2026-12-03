package org.siloserver.silo.common.emby

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient.Account
import org.siloserver.silo.common.plugins.LiveTvPlayerActivity
import org.siloserver.silo.common.plus.SiloPlusThemes
import java.net.HttpURLConnection
import java.net.URL

/**
 * Silo+ Emby: sign in to an Emby (or Jellyfin) server with its address,
 * username and password, then browse its libraries and play them in the
 * Silo+ player. Resume points and watched state go back to the Emby server.
 *
 * Shared by the phone and TV apps; plain views so a touchscreen and a D-pad
 * both work.
 */
class EmbyActivity : Activity() {

    private class Page(val key: String, val build: () -> View)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val imageLimit = Semaphore(4)
    private lateinit var root: LinearLayout
    private lateinit var headerTitle: TextView
    private lateinit var headerActions: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var tabsScroll: HorizontalScrollView
    private lateinit var content: FrameLayout
    private var acc: Account? = null
    private val kind by lazy { intent.getStringExtra(EXTRA_KIND)?.takeIf { it in EmbyClient.KINDS } ?: EmbyClient.EMBY }
    private val service get() = EmbyClient.label(kind)
    private var libraries: List<JSONObject> = emptyList()
    private val stack = ArrayList<Page>()
    private var refreshOnResume = false
    private var searchJob: Job? = null
    private var lastSearch = ""

    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }
    private val p get() = SiloPlusThemes.p
    private val face: Typeface? by lazy { SiloPlusThemes.typeface(this) }
    private val bold: Typeface? by lazy { SiloPlusThemes.typeface(this, bold = true) }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.page.toArgb())
            val inset = if (isTv) SiloPlusThemes.insetFraction else 0f
            val dm = resources.displayMetrics
            val x = (dm.widthPixels * inset).toInt() + dp(if (isTv) 40 else 14)
            val y = (dm.heightPixels * inset).toInt() + dp(if (isTv) 22 else 12)
            setPadding(x, y, x, y)
            fitsSystemWindows = true
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(MediaServerBadge.view(this, kind, dp(if (isTv) 34 else 30)), LinearLayout.LayoutParams(dp(if (isTv) 34 else 30), dp(if (isTv) 34 else 30)).apply { rightMargin = dp(10) })
        headerTitle = text(if (isTv) 28f else 24f, bold = true).apply {
            text = service
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(headerTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(headerActions)
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabs)
        }
        root.addView(tabsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
            bottomMargin = dp(10)
        })
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
        acc = EmbyClient.account(this, kind)
        if (acc == null) {
            showSignIn()
        } else {
            showMain()
            openRequested(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the player: resume points and watched marks changed.
        if (refreshOnResume) {
            refreshOnResume = false
            scope.launch {
                delay(700)
                stack.lastOrNull()?.let { render(it) }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            render(stack.last())
        } else {
            finish()
        }
    }

    // ---------- sign in ----------

    private fun showSignIn(error: String? = null) {
        headerTitle.text = service
        headerActions.removeAllViews()
        tabsScroll.visibility = View.GONE
        stack.clear()
        val col = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        form.addView(text(20f, bold = true).apply { text = "Sign in to your $service server" })
        form.addView(text(14f, muted = true).apply {
            text = "Use the address you open $service at in a browser, and your $service username and password."
            setPadding(0, dp(6), 0, dp(10))
        })
        val address = field(form, "Server address", EmbyClient.lastAddress(this, kind), "192.168.1.20:8096 or https://$kind.example.com",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val user = field(form, "Username", EmbyClient.lastUser(this, kind), "Your $service username", InputType.TYPE_CLASS_TEXT)
        val password = field(form, "Password", "", "Leave empty if you have none",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        var shown = false
        val toggle = chip("Show password") {}
        toggle.setOnClickListener {
            shown = !shown
            password.inputType = InputType.TYPE_CLASS_TEXT or
                if (shown) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
            password.setSelection(password.text.length)
            toggle.text = if (shown) "Hide password" else "Show password"
        }
        form.addView(toggle, wrap().apply { topMargin = dp(8) })
        val status = text(14f, muted = true).apply {
            text = error.orEmpty()
            if (error != null) setTextColor(0xFFFF8A80.toInt())
            setPadding(0, dp(8), 0, dp(8))
        }
        val spinner = ProgressBar(this).apply { visibility = View.GONE }
        val signIn = button("Sign in") {}
        fun submit() {
            if (spinner.visibility == View.VISIBLE) return
            spinner.visibility = View.VISIBLE
            status.setTextColor(p.secondaryText.toArgb())
            status.text = "Connecting…"
            signIn.isEnabled = false
            scope.launch {
                try {
                    acc = EmbyClient.signIn(this@EmbyActivity, kind, address.text.toString(), user.text.toString(), password.text.toString())
                    showMain()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    spinner.visibility = View.GONE
                    signIn.isEnabled = true
                    status.setTextColor(0xFFFF8A80.toInt())
                    status.text = t.message ?: "Sign-in failed"
                }
            }
        }
        signIn.setOnClickListener { submit() }
        password.imeOptions = EditorInfo.IME_ACTION_GO
        password.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(signIn)
        actions.addView(spinner, LinearLayout.LayoutParams(dp(32), dp(32)).apply { leftMargin = dp(14) })
        form.addView(actions, wrap().apply { topMargin = dp(14) })
        form.addView(status)
        col.addView(form, LinearLayout.LayoutParams(dp(if (isTv) 560 else 520).coerceAtMost(resources.displayMetrics.widthPixels - dp(28)), ViewGroup.LayoutParams.WRAP_CONTENT))
        content.removeAllViews()
        content.addView(scroll(col), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        (if (address.text.isEmpty()) address else if (user.text.isEmpty()) user else password).requestFocus()
    }

    private fun field(form: LinearLayout, label: String, value: String, hint: String, kind: Int): EditText {
        form.addView(text(14f, bold = true).apply {
            text = label
            setPadding(0, dp(10), 0, dp(4))
        })
        val e = EditText(this).apply {
            setText(value)
            this.hint = hint
            inputType = kind
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_NEXT
            setTextColor(p.text.toArgb())
            setHintTextColor(p.secondaryText.toArgb())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            face?.let { typeface = it }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            val idle = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 12)
            val focus = rounded(p.surfaceElevated.toArgb(), p.primary.toArgb(), 12, 2)
            background = idle
            setOnFocusChangeListener { v, has -> v.background = if (has) focus else idle }
        }
        form.addView(e, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return e
    }

    // ---------- main ----------

    private fun showMain() {
        val a = acc ?: return showSignIn()
        headerTitle.text = "$service · ${a.serverName}"
        headerActions.removeAllViews()
        headerActions.addView(chip("${a.userName} · Sign out") { confirmSignOut() })
        tabsScroll.visibility = View.VISIBLE
        buildTabs()
        openTab("home")
        scope.launch {
            try {
                val views = EmbyClient.get(this@EmbyActivity, a, "/Users/${a.userId}/Views")
                libraries = EmbyClient.items(views).filter { it.optString("CollectionType").lowercase() !in HIDDEN_LIBRARIES }
                buildTabs()
                styleTabs(stack.firstOrNull()?.key ?: "home")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t)) expired()
            }
        }
    }

    private fun confirmSignOut() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setMessage("Sign out of ${acc?.serverName ?: service} on this device?")
            .setPositiveButton("Sign out") { _, _ ->
                EmbyClient.signOut(this, kind)
                acc = null
                libraries = emptyList()
                showSignIn()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun expired() {
        EmbyClient.signOut(this, kind)
        acc = null
        showSignIn("Your $service sign-in has expired or was removed on the server. Sign in again.")
    }

    private fun isAuthError(t: Throwable) = t.message == "HTTP 401"

    private fun buildTabs() {
        tabs.removeAllViews()
        val list = mutableListOf("home" to "Home", "search" to "🔍 Search")
        libraries.forEach { list += ("lib:" + it.optString("Id")) to it.optString("Name") }
        list.forEach { (id, label) ->
            tabs.addView(chip(label) { openTab(id) }.apply { tag = id }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
        }
    }

    private fun styleTabs(selected: String) {
        for (i in 0 until tabs.childCount) {
            val c = tabs.getChildAt(i) as TextView
            styleChip(c, c.tag == selected)
        }
    }

    private fun openTab(id: String) {
        stack.clear()
        styleTabs(id)
        val page = when {
            id == "search" -> Page(id) { searchView() }
            id.startsWith("lib:") -> {
                val lib = libraries.firstOrNull { "lib:" + it.optString("Id") == id }
                if (lib != null) Page(id) { gridView(lib.optString("Id"), lib.optString("CollectionType").lowercase(), lib.optString("Name")) } else Page("home") { homeView() }
            }
            else -> Page("home") { homeView() }
        }
        push(page)
    }

    private fun push(page: Page) {
        stack += page
        render(page)
    }

    private fun render(page: Page) {
        content.removeAllViews()
        content.addView(page.build(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ---------- home ----------

    private fun homeView(): View {
        val a = acc ?: return View(this)
        val col = column()
        val fields = "&Fields=PrimaryImageAspectRatio,ProductionYear,UserData,SeriesName&EnableImageTypes=Primary,Thumb,Backdrop"
        row(col, "Continue watching", wide = true) { EmbyClient.get(this, a, "/Users/${a.userId}/Items/Resume?Limit=24&MediaTypes=Video&Recursive=true$fields") }
        row(col, "Next up", wide = true) { EmbyClient.get(this, a, "/Shows/NextUp?UserId=${a.userId}&Limit=24$fields") }
        libraries.forEach { lib ->
            row(col, "Latest in ${lib.optString("Name")}", wide = false) {
                EmbyClient.get(this, a, "/Users/${a.userId}/Items/Latest?ParentId=${lib.optString("Id")}&Limit=20$fields")
            }
        }
        if (libraries.isEmpty()) {
            col.addView(text(14f, muted = true).apply {
                text = "Loading your libraries…"
                setPadding(0, dp(16), 0, 0)
            })
            // Rebuilt once the library list arrives.
            scope.launch {
                repeat(40) {
                    delay(250)
                    if (libraries.isNotEmpty()) {
                        if (stack.size == 1 && stack[0].key == "home") render(stack[0])
                        return@launch
                    }
                }
            }
        }
        return scroll(col)
    }

    /** A titled row of cards that fills in when its items arrive, and hides if there are none. */
    private fun row(col: LinearLayout, title: String, wide: Boolean, load: suspend () -> JSONObject) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
        }
        box.addView(text(18f, bold = true).apply { text = title }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
            bottomMargin = dp(6)
        })
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            clipToPadding = false
            clipChildren = false
        }
        box.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = false
            addView(strip)
        })
        col.addView(box)
        scope.launch {
            val list = try {
                EmbyClient.items(load())
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t)) expired()
                return@launch
            }
            if (list.isEmpty()) return@launch
            list.forEach { strip.addView(card(it, wide), cardLp(wide)) }
            box.visibility = View.VISIBLE
        }
    }

    // ---------- grids (libraries, folders, search) ----------

    private fun gridView(parentId: String, collectionType: String, title: String): View {
        val a = acc ?: return View(this)
        val col = column()
        var sort = "SortName"
        val sorts = linkedMapOf("SortName" to "A–Z", "DateCreated" to "Recently added", "ProductionYear,SortName" to "Year", "CommunityRating" to "Rating")
        val sortRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val more = button("Load more") {}.apply { visibility = View.GONE }
        val status = text(14f, muted = true).apply { setPadding(0, dp(10), 0, 0) }
        if (stack.size > 1) col.addView(text(20f, bold = true).apply { text = title; setPadding(0, 0, 0, dp(8)) })
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(sortRow) }, wrap())
        col.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(status)
        col.addView(more, wrap().apply { topMargin = dp(12) })
        val types = when (collectionType) {
            "movies" -> "&IncludeItemTypes=Movie&Recursive=true"
            "tvshows" -> "&IncludeItemTypes=Series&Recursive=true"
            "boxsets" -> "&IncludeItemTypes=BoxSet&Recursive=true"
            "musicvideos" -> "&IncludeItemTypes=MusicVideo&Recursive=true"
            else -> ""
        }
        var loaded = 0
        var filler: GridFiller? = null
        fun load(reset: Boolean) {
            if (reset) {
                loaded = 0
                grid.removeAllViews()
                filler = GridFiller(grid)
            }
            more.visibility = View.GONE
            status.text = "Loading…"
            val order = if (sort == "SortName") "Ascending" else "Descending"
            scope.launch {
                try {
                    val r = EmbyClient.get(this@EmbyActivity, a,
                        "/Users/${a.userId}/Items?ParentId=$parentId$types&SortBy=$sort&SortOrder=$order&StartIndex=$loaded&Limit=$PAGE" +
                            "&Fields=PrimaryImageAspectRatio,ProductionYear,UserData&EnableImageTypes=Primary,Thumb&ImageTypeLimit=1")
                    val list = EmbyClient.items(r)
                    val total = r.optInt("TotalRecordCount", loaded + list.size)
                    list.forEach { filler?.add(card(it, wide = false)) }
                    loaded += list.size
                    status.text = if (loaded == 0) "Nothing here yet" else "$loaded of $total"
                    more.visibility = if (loaded < total && list.isNotEmpty()) View.VISIBLE else View.GONE
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    if (isAuthError(t)) expired() else status.text = "Couldn't load: ${t.message}"
                }
            }
        }
        sorts.forEach { (key, label) ->
            sortRow.addView(chip(label) {
                sort = key
                for (i in 0 until sortRow.childCount) styleChip(sortRow.getChildAt(i) as TextView, sortRow.getChildAt(i).tag == sort)
                load(true)
            }.apply {
                tag = key
                styleChip(this, key == sort)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
        }
        more.setOnClickListener { load(false) }
        load(true)
        return scroll(col)
    }

    /** Lays cards out in rows as wide as the screen allows. */
    private inner class GridFiller(private val grid: LinearLayout) {
        private val perRow: Int
        private var current: LinearLayout? = null
        private var count = 0

        init {
            val dm = resources.displayMetrics
            val avail = content.width.takeIf { it > 0 } ?: (dm.widthPixels - root.paddingLeft - root.paddingRight)
            perRow = (avail / (cardWidth(false) + dp(12))).coerceAtLeast(2)
        }

        fun add(v: View) {
            if (current == null || count % perRow == 0) {
                current = LinearLayout(this@EmbyActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    clipChildren = false
                    clipToPadding = false
                }
                grid.addView(current)
            }
            current!!.addView(v, cardLp(false))
            count++
        }
    }

    private fun searchView(): View {
        val a = acc ?: return View(this)
        val col = column()
        val others = EmbyClient.accounts(this).filter { it.kind != kind }
        val box = EditText(this).apply {
            hint = if (others.isEmpty()) "Search movies, shows and episodes" else "Search all your servers"
            setText(lastSearch)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(p.text.toArgb())
            setHintTextColor(p.secondaryText.toArgb())
            face?.let { typeface = it }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 12)
        }
        col.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val status = text(14f, muted = true).apply { setPadding(0, dp(10), 0, dp(4)) }
        col.addView(status)
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        col.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // The same search on every other server Silo+ is signed in to.
        val otherGrids = others.map { other ->
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
                setPadding(0, dp(18), 0, dp(6))
                addView(MediaServerBadge.view(this@EmbyActivity, other.kind, dp(22)), LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(8) })
                addView(text(17f, bold = true).apply { text = "On ${EmbyClient.label(other.kind)} · ${other.serverName}" })
            }
            val g = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            col.addView(head)
            col.addView(g, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            Triple(other, head, g)
        }
        fun runOthers(q: String) {
            otherGrids.forEach { (other, head, g) ->
                g.removeAllViews()
                head.visibility = View.GONE
                if (q.isBlank()) return@forEach
                scope.launch {
                    val list = runCatching { EmbyClient.searchTitles(this@EmbyActivity, other, q, 40) }.getOrNull().orEmpty()
                    if (q != lastSearch || list.isEmpty()) return@launch
                    val filler = GridFiller(g)
                    list.forEach { item ->
                        filler.add(card(item, wide = false, a = other) { EmbyActivity.open(this@EmbyActivity, other.kind, item.optString("Id"), item.optString("Type")) })
                    }
                    head.visibility = View.VISIBLE
                }
            }
        }
        fun run(q: String, wait: Long) {
            lastSearch = q
            searchJob?.cancel()
            if (q.isBlank()) {
                grid.removeAllViews()
                status.text = ""
                runOthers("")
                return
            }
            searchJob = scope.launch {
                delay(wait)
                status.text = "Searching…"
                try {
                    val r = EmbyClient.get(this@EmbyActivity, a,
                        "/Users/${a.userId}/Items?SearchTerm=${EmbyClient.enc(q.trim())}&Recursive=true&IncludeItemTypes=Movie,Series,Episode,BoxSet,MusicVideo,Video" +
                            "&Limit=60&Fields=PrimaryImageAspectRatio,ProductionYear,UserData,SeriesName&EnableImageTypes=Primary,Thumb&ImageTypeLimit=1")
                    val list = EmbyClient.items(r)
                    grid.removeAllViews()
                    val filler = GridFiller(grid)
                    list.forEach { filler.add(card(it, wide = false)) }
                    status.text = if (list.isEmpty()) "No results on ${a.serverName} for \"$q\"" else "${list.size} results on ${a.serverName}"
                    runOthers(q)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    if (isAuthError(t)) expired() else status.text = "Search failed: ${t.message}"
                }
            }
        }
        box.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                if (q != lastSearch) run(q, 450)
            }
        })
        box.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                run(box.text.toString(), 0)
                true
            } else {
                false
            }
        }
        if (lastSearch.isNotBlank()) run(lastSearch, 0)
        if (!isTv) box.requestFocus()
        return scroll(col)
    }

    // ---------- cards ----------

    private fun cardWidth(wide: Boolean) = dp(if (wide) (if (isTv) 240 else 210) else (if (isTv) 132 else 112))
    private fun cardLp(wide: Boolean) = LinearLayout.LayoutParams(
        cardWidth(wide),
        dp(if (wide) (if (isTv) 186 else 166) else (if (isTv) 236 else 210)),
    ).apply { rightMargin = dp(12) }

    @SuppressLint("SetTextI18n")
    private fun card(item: JSONObject, wide: Boolean, a: Account = acc!!, onOpen: (() -> Unit)? = null): View {
        val type = item.optString("Type")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val art = FrameLayout(this).apply {
            background = rounded(p.surfaceElevated.toArgb(), 0, 10)
            clipToOutline = true
        }
        art.addView(text(12f, bold = true).apply {
            text = item.optString("Name")
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        art.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val ud = item.optJSONObject("UserData")
        val pct = ud?.optDouble("PlayedPercentage", 0.0) ?: 0.0
        if (pct > 0.5 && ud?.optBoolean("Played") != true) {
            val track = FrameLayout(this).apply { setBackgroundColor(0x88000000.toInt()) }
            track.addView(View(this).apply { setBackgroundColor(p.primary.toArgb()) },
                FrameLayout.LayoutParams((cardWidth(wide) * pct / 100).toInt(), ViewGroup.LayoutParams.MATCH_PARENT))
            art.addView(track, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM))
        }
        if (ud?.optBoolean("Played") == true || (ud?.optInt("UnplayedItemCount", -1) ?: -1) > 0) {
            val unplayed = ud?.optInt("UnplayedItemCount", 0) ?: 0
            art.addView(text(11f, bold = true).apply {
                text = if (unplayed > 0) unplayed.toString() else "✓"
                setTextColor(p.onPrimary.toArgb())
                gravity = Gravity.CENTER
                background = rounded(p.primary.toArgb(), 0, 11)
                setPadding(dp(6), 0, dp(6), 0)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(22), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
        }
        box.addView(art, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val (line1, line2) = when (type) {
            "Episode" -> item.optString("SeriesName").ifBlank { item.optString("Name") } to episodeLabel(item)
            else -> item.optString("Name") to item.optInt("ProductionYear").takeIf { it > 0 }?.toString().orEmpty()
        }
        box.addView(text(12f, bold = true).apply {
            text = line1
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(4), dp(2), 0)
        })
        box.addView(text(11f, muted = true).apply {
            text = line2
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), 0, dp(2), 0)
        })
        val idle = rounded(Color.TRANSPARENT, Color.TRANSPARENT, 12)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x40), p.primary.toArgb(), 12, 3)
        box.background = idle
        box.setOnFocusChangeListener { v, has ->
            v.background = if (has) focus else idle
            v.animate().scaleX(if (has) 1.05f else 1f).scaleY(if (has) 1.05f else 1f).setDuration(120).start()
        }
        box.setOnClickListener { if (onOpen != null) onOpen() else open(item) }
        if (onOpen == null) {
            box.setOnLongClickListener { options(item); true }
            box.setOnKeyListener { _, code, ev ->
                if (ev.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_INFO)) {
                    options(item)
                    true
                } else {
                    false
                }
            }
        }
        // Episodes in wide rows show their own still; otherwise the poster.
        val tags = item.optJSONObject("ImageTags")
        val url = when {
            wide && type == "Episode" && tags?.has("Primary") == true -> EmbyClient.imageUrl(a, item.optString("Id"), "Primary", tags!!.optString("Primary"), 270)
            wide && tags?.has("Thumb") == true -> EmbyClient.imageUrl(a, item.optString("Id"), "Thumb", tags!!.optString("Thumb"), 270)
            wide && item.optString("ParentThumbItemId").isNotEmpty() -> EmbyClient.imageUrl(a, item.optString("ParentThumbItemId"), "Thumb", item.optString("ParentThumbImageTag"), 270)
            wide && (item.optJSONArray("BackdropImageTags")?.length() ?: 0) > 0 -> EmbyClient.imageUrl(a, item.optString("Id"), "Backdrop", item.optJSONArray("BackdropImageTags")!!.optString(0), 270)
            wide && item.optString("ParentBackdropItemId").isNotEmpty() -> EmbyClient.imageUrl(a, item.optString("ParentBackdropItemId"), "Backdrop", "", 270)
            !wide && type == "Episode" && item.optString("SeriesId").isNotEmpty() && item.optString("SeriesPrimaryImageTag").isNotEmpty() ->
                EmbyClient.imageUrl(a, item.optString("SeriesId"), "Primary", item.optString("SeriesPrimaryImageTag"))
            tags?.has("Primary") == true -> EmbyClient.imageUrl(a, item.optString("Id"), "Primary", tags!!.optString("Primary"))
            else -> null
        }
        if (url != null) loadImage(img, url, a.token)
        return box
    }

    private fun episodeLabel(item: JSONObject): String {
        val s = item.optInt("ParentIndexNumber", -1)
        val e = item.optInt("IndexNumber", -1)
        val code = if (s >= 0 && e >= 0) "S${s}E$e · " else if (e >= 0) "E$e · " else ""
        return code + item.optString("Name")
    }

    // ---------- opening things ----------

    /** Opens the item Silo's search (or another server's results) asked for, over Home. */
    private fun openRequested(i: Intent?) {
        val id = i?.getStringExtra(EXTRA_ITEM)?.takeIf { it.isNotEmpty() } ?: return
        i.removeExtra(EXTRA_ITEM)
        when (i.getStringExtra(EXTRA_TYPE)) {
            "Series" -> push(Page("series") { seriesView(id, null) })
            else -> push(Page("item") { detailView(id) })
        }
    }

    private fun open(item: JSONObject) {
        when (item.optString("Type")) {
            "Series" -> push(Page("series") { seriesView(item.optString("Id"), null) })
            "Season" -> push(Page("series") { seriesView(item.optString("SeriesId"), item.optString("Id")) })
            "Movie", "Episode", "Video", "MusicVideo", "Trailer", "TvChannel" -> push(Page("item") { detailView(item.optString("Id")) })
            else -> if (item.optBoolean("IsFolder")) {
                push(Page("folder") { gridView(item.optString("Id"), item.optString("CollectionType").lowercase(), item.optString("Name")) })
            } else {
                push(Page("item") { detailView(item.optString("Id")) })
            }
        }
    }

    private fun options(item: JSONObject) {
        val playable = !item.optBoolean("IsFolder") && item.optString("Type") != "Series"
        val ud = item.optJSONObject("UserData")
        val played = ud?.optBoolean("Played") == true
        val resumeMs = (ud?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000
        val labels = mutableListOf<String>()
        if (playable) {
            labels += if (resumeMs > 0) "▶  Resume from ${clock(resumeMs)}" else "▶  Play"
            if (resumeMs > 0) labels += "↺  Play from the start"
        }
        labels += "ℹ  Details"
        labels += if (played) "○  Mark as unwatched" else "✓  Mark as watched"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(item.optString("Name"))
            .setItems(labels.toTypedArray()) { _, which ->
                val l = labels[which]
                when {
                    l.startsWith("▶") -> play(item, resume = true)
                    l.startsWith("↺") -> play(item, resume = false)
                    l.startsWith("ℹ") -> open(item)
                    else -> setPlayed(item.optString("Id"), !played)
                }
            }
            .show()
    }

    private fun setPlayed(id: String, played: Boolean) {
        val a = acc ?: return
        scope.launch {
            try {
                EmbyClient.send(this@EmbyActivity, a, if (played) "POST" else "DELETE", "/Users/${a.userId}/PlayedItems/$id")
                Toast.makeText(this@EmbyActivity, if (played) "Marked as watched" else "Marked as unwatched", Toast.LENGTH_SHORT).show()
                stack.lastOrNull()?.let { render(it) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Toast.makeText(this@EmbyActivity, "Couldn't update: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- details ----------

    @SuppressLint("SetTextI18n")
    private fun detailView(id: String): View {
        val a = acc ?: return View(this)
        val col = column()
        val status = text(14f, muted = true).apply { text = "Loading…" }
        col.addView(status)
        scope.launch {
            val item = try {
                EmbyClient.get(this@EmbyActivity, a, "/Users/${a.userId}/Items/$id")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t)) expired() else status.text = "Couldn't load: ${t.message}"
                return@launch
            }
            col.removeAllViews()
            val backdropId = when {
                (item.optJSONArray("BackdropImageTags")?.length() ?: 0) > 0 -> item.optString("Id")
                item.optString("ParentBackdropItemId").isNotEmpty() -> item.optString("ParentBackdropItemId")
                else -> null
            }
            val stillId = if (item.optString("Type") == "Episode" && item.optJSONObject("ImageTags")?.has("Primary") == true) item.optString("Id") else null
            val imgId = stillId ?: backdropId
            if (imgId != null) {
                val img = ImageView(this@EmbyActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = rounded(p.surfaceElevated.toArgb(), 0, 14)
                    clipToOutline = true
                }
                col.addView(img, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (isTv) 230 else 190)).apply { bottomMargin = dp(12) })
                loadImage(img, EmbyClient.imageUrl(a, imgId, if (imgId == stillId) "Primary" else "Backdrop", "", 720))
            }
            if (item.optString("Type") == "Episode") {
                col.addView(text(15f, muted = true).apply { text = item.optString("SeriesName") })
            }
            col.addView(text(if (isTv) 26f else 22f, bold = true).apply {
                text = if (item.optString("Type") == "Episode") episodeLabel(item) else item.optString("Name")
            })
            val meta = listOfNotNull(
                item.optInt("ProductionYear").takeIf { it > 0 }?.toString(),
                item.optLong("RunTimeTicks").takeIf { it > 0 }?.let { runtime(it / 10_000) },
                item.optString("OfficialRating").ifBlank { null },
                item.optDouble("CommunityRating", 0.0).takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                item.optJSONArray("Genres")?.let { g -> (0 until g.length()).joinToString(", ") { g.optString(it) } }?.ifBlank { null },
            ).joinToString("  ·  ")
            if (meta.isNotEmpty()) col.addView(text(14f, muted = true).apply { text = meta; setPadding(0, dp(4), 0, 0) })
            val ud = item.optJSONObject("UserData")
            val resumeMs = (ud?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000
            val played = ud?.optBoolean("Played") == true
            val actions = LinearLayout(this@EmbyActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val first = button(if (resumeMs > 0) "▶ Resume from ${clock(resumeMs)}" else "▶ Play") { play(item, resume = true) }
            actions.addView(first, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
            if (resumeMs > 0) {
                actions.addView(button("↺ From the start") { play(item, resume = false) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
            }
            actions.addView(button(if (played) "○ Unwatched" else "✓ Watched") { setPlayed(item.optString("Id"), !played) })
            if (item.optString("Type") == "Episode" && item.optString("SeriesId").isNotEmpty()) {
                actions.addView(button("All episodes") { push(Page("series") { seriesView(item.optString("SeriesId"), item.optString("SeasonId").ifBlank { null }) }) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
            }
            col.addView(HorizontalScrollView(this@EmbyActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(actions)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14); bottomMargin = dp(12) })
            item.optString("Overview").takeIf { it.isNotBlank() }?.let { o ->
                col.addView(text(15f).apply { text = o.replace(Regex("<[^>]+>"), "") })
            }
            if (isTv) first.requestFocus()
        }
        return scroll(col)
    }

    @SuppressLint("SetTextI18n")
    private fun seriesView(seriesId: String, seasonId: String?): View {
        val a = acc ?: return View(this)
        val col = column()
        val status = text(14f, muted = true).apply { text = "Loading…" }
        col.addView(status)
        scope.launch {
            val (series, seasons) = try {
                EmbyClient.get(this@EmbyActivity, a, "/Users/${a.userId}/Items/$seriesId") to
                    EmbyClient.items(EmbyClient.get(this@EmbyActivity, a, "/Shows/$seriesId/Seasons?UserId=${a.userId}&Fields=UserData"))
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t)) expired() else status.text = "Couldn't load: ${t.message}"
                return@launch
            }
            col.removeAllViews()
            if ((series.optJSONArray("BackdropImageTags")?.length() ?: 0) > 0) {
                val img = ImageView(this@EmbyActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = rounded(p.surfaceElevated.toArgb(), 0, 14)
                    clipToOutline = true
                }
                col.addView(img, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (isTv) 200 else 170)).apply { bottomMargin = dp(12) })
                loadImage(img, EmbyClient.imageUrl(a, seriesId, "Backdrop", "", 720))
            }
            col.addView(text(if (isTv) 26f else 22f, bold = true).apply { text = series.optString("Name") })
            val meta = listOfNotNull(
                series.optInt("ProductionYear").takeIf { it > 0 }?.toString(),
                series.optString("OfficialRating").ifBlank { null },
                series.optDouble("CommunityRating", 0.0).takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                "${seasons.size} season" + if (seasons.size == 1) "" else "s",
            ).joinToString("  ·  ")
            col.addView(text(14f, muted = true).apply { text = meta; setPadding(0, dp(4), 0, dp(8)) })
            val playNext = button("▶ Play") {}
            col.addView(playNext, wrap())
            playNext.visibility = View.GONE
            scope.launch {
                runCatching {
                    EmbyClient.items(EmbyClient.get(this@EmbyActivity, a, "/Shows/NextUp?UserId=${a.userId}&SeriesId=$seriesId&Limit=1&Fields=UserData")).firstOrNull()
                }.getOrNull()?.let { next ->
                    val resume = (next.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L) > 0
                    playNext.text = (if (resume) "▶ Resume " else "▶ Play ") + episodeLabel(next)
                    playNext.setOnClickListener { play(next, resume = true) }
                    playNext.visibility = View.VISIBLE
                    if (isTv) playNext.requestFocus()
                }
            }
            series.optString("Overview").takeIf { it.isNotBlank() }?.let { o ->
                col.addView(text(14f).apply {
                    text = o.replace(Regex("<[^>]+>"), "")
                    maxLines = 4
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, 0, 0, dp(8))
                })
            }
            val seasonRow = LinearLayout(this@EmbyActivity).apply { orientation = LinearLayout.HORIZONTAL }
            col.addView(HorizontalScrollView(this@EmbyActivity).apply { isHorizontalScrollBarEnabled = false; addView(seasonRow) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(8) })
            val episodes = LinearLayout(this@EmbyActivity).apply { orientation = LinearLayout.VERTICAL }
            col.addView(episodes, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            var job: Job? = null
            fun showSeason(season: JSONObject) {
                for (i in 0 until seasonRow.childCount) styleChip(seasonRow.getChildAt(i) as TextView, seasonRow.getChildAt(i).tag == season.optString("Id"))
                episodes.removeAllViews()
                episodes.addView(text(14f, muted = true).apply { text = "Loading episodes…" })
                job?.cancel()
                job = scope.launch {
                    val list = try {
                        EmbyClient.items(EmbyClient.get(this@EmbyActivity, a,
                            "/Shows/$seriesId/Episodes?UserId=${a.userId}&SeasonId=${season.optString("Id")}&Fields=Overview,UserData,MediaSources"))
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        episodes.removeAllViews()
                        episodes.addView(text(14f, muted = true).apply { text = "Couldn't load episodes: ${t.message}" })
                        return@launch
                    }
                    episodes.removeAllViews()
                    if (list.isEmpty()) episodes.addView(text(14f, muted = true).apply { text = "No episodes in this season" })
                    list.forEach { ep -> episodes.addView(episodeRow(ep), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }) }
                }
            }
            seasons.forEach { s ->
                seasonRow.addView(chip(s.optString("Name")) { showSeason(s) }.apply { tag = s.optString("Id") },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
            val start = seasons.firstOrNull { it.optString("Id") == seasonId }
                ?: seasons.firstOrNull { it.optJSONObject("UserData")?.optBoolean("Played") != true && it.optInt("IndexNumber") > 0 }
                ?: seasons.firstOrNull()
            if (start != null) showSeason(start) else col.addView(text(14f, muted = true).apply { text = "No seasons yet" })
        }
        return scroll(col)
    }

    @SuppressLint("SetTextI18n")
    private fun episodeRow(ep: JSONObject): View {
        val a = acc!!
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isFocusable = true
            isClickable = true
            setPadding(dp(8), dp(8), dp(8), dp(8))
            gravity = Gravity.CENTER_VERTICAL
        }
        val art = FrameLayout(this).apply {
            background = rounded(p.surfaceElevated.toArgb(), 0, 8)
            clipToOutline = true
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        art.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val ud = ep.optJSONObject("UserData")
        val pct = ud?.optDouble("PlayedPercentage", 0.0) ?: 0.0
        val w = dp(if (isTv) 176 else 140)
        if (pct > 0.5 && ud?.optBoolean("Played") != true) {
            art.addView(View(this).apply { setBackgroundColor(p.primary.toArgb()) }, FrameLayout.LayoutParams((w * pct / 100).toInt(), dp(4), Gravity.BOTTOM))
        }
        row.addView(art, LinearLayout.LayoutParams(w, w * 9 / 16))
        if (ep.optJSONObject("ImageTags")?.has("Primary") == true) {
            loadImage(img, EmbyClient.imageUrl(a, ep.optString("Id"), "Primary", ep.optJSONObject("ImageTags")!!.optString("Primary"), 240))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        val e = ep.optInt("IndexNumber", -1)
        texts.addView(text(15f, bold = true).apply {
            text = (if (e >= 0) "$e. " else "") + ep.optString("Name") + if (ud?.optBoolean("Played") == true) "  ✓" else ""
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val meta = listOfNotNull(
            ep.optLong("RunTimeTicks").takeIf { it > 0 }?.let { runtime(it / 10_000) },
            (ud?.optLong("PlaybackPositionTicks") ?: 0L).takeIf { it > 0 }?.let { "stopped at ${clock(it / 10_000)}" },
        ).joinToString("  ·  ")
        if (meta.isNotEmpty()) texts.addView(text(12f, muted = true).apply { text = meta })
        ep.optString("Overview").takeIf { it.isNotBlank() }?.let { o ->
            texts.addView(text(13f, muted = true).apply {
                text = o.replace(Regex("<[^>]+>"), "")
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val idle = rounded(Color.TRANSPARENT, Color.TRANSPARENT, 12)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x30), p.primary.toArgb(), 12, 2)
        row.background = idle
        row.setOnFocusChangeListener { v, has -> v.background = if (has) focus else idle }
        row.setOnClickListener { play(ep, resume = true) }
        row.setOnLongClickListener { options(ep); true }
        row.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_INFO)) {
                options(ep)
                true
            } else {
                false
            }
        }
        return row
    }

    // ---------- playback ----------

    /**
     * Plays [item] in the Silo+ player. An episode brings the rest of its
     * season along, so Next and the end of an episode carry on to the next one.
     */
    private fun play(item: JSONObject, resume: Boolean) {
        val a = acc ?: return
        Toast.makeText(this, "Starting ${item.optString("Name")}…", Toast.LENGTH_SHORT).show()
        scope.launch {
            try {
                val id = item.optString("Id")
                var list: List<JSONObject> = emptyList()
                if (item.optString("Type") == "Episode" && item.optString("SeriesId").isNotEmpty() && item.optString("SeasonId").isNotEmpty()) {
                    list = EmbyClient.items(EmbyClient.get(this@EmbyActivity, a,
                        "/Shows/${item.optString("SeriesId")}/Episodes?UserId=${a.userId}&SeasonId=${item.optString("SeasonId")}&Fields=UserData,MediaSources"))
                }
                if (list.none { it.optString("Id") == id }) list = listOf(EmbyClient.get(this@EmbyActivity, a, "/Users/${a.userId}/Items/$id"))
                val items = JSONArray()
                var index = 0
                list.forEach { ep ->
                    val src = ep.optJSONArray("MediaSources")?.optJSONObject(0) ?: return@forEach
                    val sourceId = src.optString("Id").ifBlank { ep.optString("Id") }
                    val isChosen = ep.optString("Id") == id
                    if (isChosen) index = items.length()
                    val startMs = if (isChosen && resume) (ep.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000 else 0L
                    val name = if (ep.optString("Type") == "Episode") ep.optString("SeriesName") + " — " + episodeLabel(ep) else ep.optString("Name")
                    items.put(
                        JSONObject()
                            .put("type", "movie")
                            .put("id", ep.optString("Id"))
                            .put("name", name)
                            .put("url", EmbyClient.streamUrl(this@EmbyActivity, a, ep.optString("Id"), sourceId, src.optString("Container")))
                            .put("start", startMs)
                            .put("emby", EmbyClient.reportSpec(a, ep.optString("Id"), sourceId)),
                    )
                }
                if (items.length() == 0) {
                    Toast.makeText(this@EmbyActivity, "Emby has no playable file for this", Toast.LENGTH_LONG).show()
                    return@launch
                }
                refreshOnResume = true
                LiveTvPlayerActivity.start(this@EmbyActivity, JSONObject().put("base", a.api).put("items", items).put("index", index).toString())
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t)) expired() else Toast.makeText(this@EmbyActivity, "Can't play: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- images ----------

    private fun loadImage(view: ImageView, url: String, token: String? = acc?.token) {
        cache.get(url)?.let {
            view.setImageBitmap(it)
            return
        }
        view.tag = url
        scope.launch {
            val bmp = imageLimit.withPermit {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val c = URL(url).openConnection() as HttpURLConnection
                        c.connectTimeout = 10_000
                        c.readTimeout = 15_000
                        token?.let { c.setRequestProperty("X-Emby-Token", it) }
                        try {
                            if (c.responseCode != 200) null else c.inputStream.use { BitmapFactory.decodeStream(it) }
                        } finally {
                            c.disconnect()
                        }
                    }.getOrNull()
                }
            } ?: return@launch
            cache.put(url, bmp)
            if (view.tag == url) view.setImageBitmap(bmp)
        }
    }

    // ---------- helpers ----------

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun runtime(ms: Long): String {
        val m = ms / 60_000
        return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(2), 0, dp(2), dp(24))
        clipChildren = false
        clipToPadding = false
    }

    private fun scroll(v: View) = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun wrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        (if (bold) this@EmbyActivity.bold ?: Typeface.DEFAULT_BOLD else face)?.let { typeface = it }
    }

    private fun button(label: String, onClick: () -> Unit) = text(16f, bold = true).apply {
        text = label
        isFocusable = true
        isClickable = true
        setPadding(dp(20), dp(12), dp(20), dp(12))
        setOnClickListener { onClick() }
        val idle = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 24)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x55), p.primary.toArgb(), 24, 3)
        background = idle
        setOnFocusChangeListener { v, has -> v.background = if (has) focus else idle }
    }

    private fun chip(label: String, onClick: () -> Unit) = text(14f, bold = true).apply {
        text = label
        isFocusable = true
        isClickable = true
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onClick() }
        styleChip(this, false)
    }

    private fun styleChip(v: TextView, selected: Boolean) {
        val idle = rounded(if (selected) p.primary.toArgb() else p.surfaceElevated.toArgb(), if (selected) p.primary.toArgb() else p.border.toArgb(), 20)
        val focus = rounded(if (selected) p.primary.toArgb() else withAlpha(p.primary.toArgb(), 0x55), Color.WHITE, 20, 3)
        v.setTextColor(if (selected) p.onPrimary.toArgb() else p.text.toArgb())
        v.background = idle
        v.setOnFocusChangeListener { x, has -> x.background = if (has) focus else idle }
    }

    private fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private fun rounded(fill: Int, stroke: Int, radius: Int, width: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(width), stroke)
    }

    companion object {
        private const val PAGE = 60
        private val HIDDEN_LIBRARIES = setOf("music", "books", "audiobooks", "photos", "livetv", "playlists")

        /** Posters and stills, shared across opens of this screen. */
        private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }

        private const val EXTRA_KIND = "kind"
        private const val EXTRA_ITEM = "item"
        private const val EXTRA_TYPE = "type"

        fun start(context: Context, kind: String = EmbyClient.EMBY) {
            context.startActivity(Intent(context, EmbyActivity::class.java).apply {
                putExtra(EXTRA_KIND, kind)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        /** Opens one movie or show on a server, from Silo's search. */
        fun open(context: Context, kind: String, itemId: String, type: String) {
            context.startActivity(Intent(context, EmbyActivity::class.java).apply {
                putExtra(EXTRA_KIND, kind)
                putExtra(EXTRA_ITEM, itemId)
                putExtra(EXTRA_TYPE, type)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }
}
