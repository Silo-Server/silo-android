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
import android.net.Uri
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient.Account
import org.siloserver.silo.common.emby.MediaApi.Img
import org.siloserver.silo.common.plugins.LiveTvPlayerActivity
import org.siloserver.silo.common.plugins.SiloPlusPlayer
import org.siloserver.silo.common.plus.SiloPlusThemes
import java.net.HttpURLConnection
import java.net.URL

/**
 * Silo+ media servers: sign in to Emby, Jellyfin (address, username and
 * password) or Plex (a plex.tv/link code, or the Plex account's email or
 * username and password), browse the libraries and play them in the Silo+
 * player. Resume points and watched state go back to the server.
 *
 * Also the title page Silo's search opens: one movie or show with every
 * place it is available (Silo, each server, each version) to pick from.
 *
 * Shared by the phone and TV apps; plain views so a touchscreen and a D-pad
 * both work.
 */
class EmbyActivity : Activity() {

    private class Page(val key: String, val build: () -> View)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val imageLimit = Semaphore(4)
    private lateinit var root: LinearLayout
    private lateinit var headerBadge: FrameLayout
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
    /** The page's multi-select while it is on; Back leaves it first. */
    private var activeSelection: Selection? = null
    private var lastSearch = ""

    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }
    private val p get() = SiloPlusThemes.p
    private val face: Typeface? by lazy { SiloPlusThemes.typeface(this) }
    private val bold: Typeface? by lazy { SiloPlusThemes.typeface(this, bold = true) }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        if (intent.hasExtra(EXTRA_KIND)) org.siloserver.silo.common.plus.PlusOtherServers.rememberKind(this, kind)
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
        val badge = dp(if (isTv) 34 else 30)
        headerBadge = FrameLayout(this)
        header.addView(headerBadge, LinearLayout.LayoutParams(badge, badge).apply { rightMargin = dp(10) })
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
        val title = intent.getStringExtra(EXTRA_TITLE)?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (title != null) {
            showTitle(title)
            return
        }
        setBadge(kind)
        acc = EmbyClient.account(this, kind)
        if (acc == null) {
            showSignIn()
        } else {
            showMain()
            openRequested(intent)
            if (intent.getStringExtra(EXTRA_ITEM).isNullOrEmpty() && MediaProfiles.askEachTime(this, kind) && MediaProfiles.list(this, kind).size > 1) {
                root.post { profiles(whoIsWatching = true) }
            }
        }
    }

    // ---------- profiles ----------

    /** Who's using this server: switch person, add someone, or sign out. */
    @SuppressLint("SetTextI18n")
    private fun profiles(whoIsWatching: Boolean = false) {
        val a = acc ?: return
        val people = MediaProfiles.list(this, kind).sortedBy { it.userName.lowercase() }
        val rows = ArrayList<Pair<String, () -> Unit>>()
        people.forEach { pr ->
            val current = pr.userId == a.userId && pr.userName == a.userName
            rows += ((if (current) "✓  " else "👤  ") + pr.userName) to { if (!current) switchProfile(pr) }
        }
        if (!whoIsWatching) {
            rows += "＋  Add a person" to { addPerson(a) }
            val ask = MediaProfiles.askEachTime(this, kind)
            rows += "Ask who's watching when ${service} opens: ${if (ask) "On" else "Off"}" to {
                MediaProfiles.setAskEachTime(this, kind, !ask)
                profiles()
            }
            if (people.size > 1) rows += "Remove a person from this device" to { removePerson(people.filterNot { it.userId == a.userId && it.userName == a.userName }) }
            rows += "Sign out of ${a.serverName}" to { confirmSignOut() }
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (whoIsWatching) "Who's watching?" else "Profiles on ${a.serverName}")
            .setItems(rows.map { it.first }.toTypedArray()) { _, w -> rows[w].second() }
            .show()
    }

    private fun switchProfile(to: Account) {
        MediaProfiles.switchTo(this, to)
        acc = to
        libraries = emptyList()
        stack.clear()
        showMain()
        Toast.makeText(this, "Now watching as ${to.userName}", Toast.LENGTH_SHORT).show()
        // A sign-in removed on the server shows up on the first request; showMain handles it as expired.
    }

    private fun removePerson(others: List<Account>) {
        if (others.isEmpty()) return
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Remove from this device")
            .setItems(others.map { it.userName }.toTypedArray()) { _, w ->
                MediaProfiles.forget(this, others[w])
                Toast.makeText(this, "${others[w].userName} removed from this device", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun addPerson(a: Account) {
        if (a.kind == EmbyClient.PLEX) {
            addPlexHomeUser(a)
            return
        }
        scope.launch {
            val saved = MediaProfiles.list(this@EmbyActivity, kind).map { it.userId }.toSet()
            val users = runCatching { EmbyClient.publicUsers(this@EmbyActivity, a.api) }.getOrDefault(emptyList())
                .filter { it.optString("Id") !in saved }
            val names = users.map { it.optString("Name") + if (it.optBoolean("HasPassword")) "  🔒" else "" } + "Someone else (type their username)"
            AlertDialog.Builder(this@EmbyActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Add a person on ${a.serverName}")
                .setItems(names.toTypedArray()) { _, w ->
                    val u = users.getOrNull(w)
                    when {
                        u == null -> askLogin(a, "", true)
                        u.optBoolean("HasPassword") -> askLogin(a, u.optString("Name"), false)
                        else -> signInPerson(a, u.optString("Name"), "")
                    }
                }
                .show()
        }
    }

    private fun askLogin(a: Account, name: String, askName: Boolean) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
        }
        val user = EditText(this).apply {
            setText(name)
            hint = "Username"
            setSingleLine(true)
            visibility = if (askName) View.VISIBLE else View.GONE
        }
        val pass = EditText(this).apply {
            hint = "Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        box.addView(user)
        box.addView(pass)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (askName) "Sign in on ${a.serverName}" else "Password for $name")
            .setView(box)
            .setPositiveButton("Sign in") { _, _ -> signInPerson(a, user.text.toString().trim(), pass.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
        (if (askName) user else pass).requestFocus()
    }

    private fun signInPerson(a: Account, name: String, password: String) {
        if (name.isBlank()) return
        val previous = a
        scope.launch {
            try {
                // Signing in makes them the active person; keep the one before among the profiles.
                MediaProfiles.remember(this@EmbyActivity, previous)
                val added = EmbyClient.signIn(this@EmbyActivity, kind, a.api, name, password)
                MediaProfiles.remember(this@EmbyActivity, added)
                acc = added
                libraries = emptyList()
                stack.clear()
                showMain()
                Toast.makeText(this@EmbyActivity, "Now watching as ${added.userName}", Toast.LENGTH_SHORT).show()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Toast.makeText(this@EmbyActivity, t.message ?: "Couldn't sign in", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun addPlexHomeUser(a: Account) {
        val accountToken = MediaProfiles.plexAccountToken(this)
        if (accountToken.isEmpty()) {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Plex Home")
                .setMessage("To add the people in your Plex Home, sign out of Plex and sign in again once. Silo+ then keeps what it needs to switch between them.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        scope.launch {
            val users = try {
                PlexClient.homeUsers(this@EmbyActivity, accountToken)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Toast.makeText(this@EmbyActivity, "Couldn't load your Plex Home: ${t.message}", Toast.LENGTH_LONG).show()
                return@launch
            }
            val saved = MediaProfiles.list(this@EmbyActivity, kind).map { it.userName }.toSet()
            val others = users.filter { (it.optString("title").ifBlank { it.optString("username") }) !in saved }
            if (others.isEmpty()) {
                Toast.makeText(this@EmbyActivity, if (users.size <= 1) "Your Plex account has no Plex Home users yet. Add them at plex.tv." else "Everyone in your Plex Home is already here", Toast.LENGTH_LONG).show()
                return@launch
            }
            AlertDialog.Builder(this@EmbyActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Add someone from your Plex Home")
                .setItems(others.map { it.optString("title").ifBlank { it.optString("username") } + if (it.optBoolean("protected")) "  🔒" else "" }.toTypedArray()) { _, w ->
                    val u = others[w]
                    if (u.optBoolean("protected")) askPlexPin(a, u) else addPlexProfile(a, u, "")
                }
                .show()
        }
    }

    private fun askPlexPin(a: Account, user: JSONObject) {
        val pin = EditText(this).apply {
            hint = "PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(pin, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("PIN for ${user.optString("title")}")
            .setView(box)
            .setPositiveButton("OK") { _, _ -> addPlexProfile(a, user, pin.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
        pin.requestFocus()
    }

    private fun addPlexProfile(a: Account, user: JSONObject, pin: String) {
        scope.launch {
            try {
                val profile = MediaProfiles.plexHomeProfile(this@EmbyActivity, a, user, pin)
                MediaProfiles.remember(this@EmbyActivity, profile)
                switchProfile(profile)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Toast.makeText(this@EmbyActivity, t.message ?: "Couldn't add them", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setBadge(k: String) {
        headerBadge.removeAllViews()
        headerBadge.addView(MediaServerBadge.view(this, k, dp(if (isTv) 34 else 30)), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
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
        activeSelection?.let {
            it.end()
            return
        }
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            render(stack.last())
        } else {
            finish()
        }
    }

    // ---------- sign in ----------

    private fun showSignIn(error: String? = null) {
        if (kind == EmbyClient.PLEX) return showPlexSignIn(error)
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
        val password = passwordField(form, "Password", "Leave empty if you have none")
        val status = statusText(error)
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
                    status.setTextColor(ERROR)
                    status.text = t.message ?: "Sign-in failed"
                }
            }
        }
        signIn.setOnClickListener { submit() }
        onGo(password) { submit() }
        form.addView(actionRow(signIn, spinner), wrap().apply { topMargin = dp(14) })
        form.addView(status)
        showForm(col, form)
        (if (address.text.isEmpty()) address else if (user.text.isEmpty()) user else password).requestFocus()
    }

    /** Plex: a link code (easiest with a remote) or the Plex account's own sign-in. */
    @SuppressLint("SetTextI18n")
    private fun showPlexSignIn(error: String? = null) {
        headerTitle.text = "Plex"
        headerActions.removeAllViews()
        tabsScroll.visibility = View.GONE
        stack.clear()
        val col = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        form.addView(text(20f, bold = true).apply { text = "Sign in to Plex" })
        val status = statusText(error)
        val spinner = ProgressBar(this).apply { visibility = View.GONE }
        var pollJob: Job? = null

        fun complete(token: String) {
            pollJob?.cancel()
            spinner.visibility = View.VISIBLE
            status.setTextColor(p.secondaryText.toArgb())
            status.text = "Finding your Plex servers…"
            scope.launch {
                try {
                    // Kept (encrypted) so Profiles can switch between Plex Home users.
                    MediaProfiles.setPlexAccountToken(this@EmbyActivity, token)
                    val servers = PlexClient.servers(this@EmbyActivity, token)
                    val user = PlexClient.userName(this@EmbyActivity, token)
                    if (servers.isEmpty()) throw PlexClient.PlexException("This Plex account has no servers it can use")
                    val chosen = if (servers.size == 1) servers[0] else chooseServer(servers)
                    if (chosen == null) {
                        spinner.visibility = View.GONE
                        status.text = "Pick a server to finish signing in."
                        return@launch
                    }
                    status.text = "Connecting to ${chosen.name}…"
                    acc = PlexClient.connect(this@EmbyActivity, chosen, user)
                    showMain()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    spinner.visibility = View.GONE
                    status.setTextColor(ERROR)
                    status.text = t.message ?: "Plex sign-in failed"
                }
            }
        }

        // 1. Link code
        form.addView(text(16f, bold = true).apply {
            text = "Link with a code"
            setPadding(0, dp(12), 0, dp(4))
        })
        form.addView(text(14f, muted = true).apply { text = "Get a code, then enter it at plex.tv/link on your phone or computer." })
        val codeView = text(if (isTv) 44f else 36f, bold = true).apply {
            visibility = View.GONE
            letterSpacing = 0.25f
            setTextColor(p.primary.toArgb())
            setPadding(0, dp(8), 0, dp(4))
        }
        val getCode = button("Get a code") {}
        getCode.setOnClickListener {
            pollJob?.cancel()
            status.setTextColor(p.secondaryText.toArgb())
            status.text = "Asking Plex for a code…"
            pollJob = scope.launch {
                try {
                    val pin = PlexClient.newPin(this@EmbyActivity)
                    codeView.text = pin.code
                    codeView.visibility = View.VISIBLE
                    getCode.text = "New code"
                    status.text = "Waiting for you to enter ${pin.code} at plex.tv/link…"
                    repeat(300) {
                        delay(2000)
                        val token = runCatching { PlexClient.checkPin(this@EmbyActivity, pin) }.getOrNull()
                        if (token != null) {
                            complete(token)
                            return@launch
                        }
                    }
                    status.text = "The code expired. Get a new one."
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    status.setTextColor(ERROR)
                    status.text = "Couldn't get a code: ${t.message}"
                }
            }
        }
        form.addView(getCode, wrap().apply { topMargin = dp(10) })
        form.addView(codeView)

        // 2. Account sign-in
        form.addView(text(16f, bold = true).apply {
            text = "Or sign in with your Plex account"
            setPadding(0, dp(22), 0, 0)
        })
        val login = field(form, "Email or username", "", "you@example.com", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val password = passwordField(form, "Password", "Your Plex password")
        val twoFactor = field(form, "Two-step code (only if you use it)", "", "6-digit code", InputType.TYPE_CLASS_NUMBER)
        val signIn = button("Sign in") {}
        fun submit() {
            if (spinner.visibility == View.VISIBLE) return
            spinner.visibility = View.VISIBLE
            status.setTextColor(p.secondaryText.toArgb())
            status.text = "Signing in…"
            scope.launch {
                try {
                    val token = PlexClient.signIn(this@EmbyActivity, login.text.toString(), password.text.toString(), twoFactor.text.toString())
                    complete(token)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    spinner.visibility = View.GONE
                    status.setTextColor(ERROR)
                    status.text = t.message ?: "Plex sign-in failed"
                }
            }
        }
        signIn.setOnClickListener { submit() }
        onGo(twoFactor) { submit() }
        form.addView(actionRow(signIn, spinner), wrap().apply { topMargin = dp(14) })
        form.addView(status)
        showForm(col, form)
        getCode.requestFocus()
    }

    private suspend fun chooseServer(servers: List<PlexClient.Server>): PlexClient.Server? = suspendCancellableCoroutine { cont ->
        val d = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Which Plex server?")
            .setItems(servers.map { it.name }.toTypedArray()) { _, which -> if (cont.isActive) cont.resumeWith(Result.success(servers[which])) }
            .setOnCancelListener { if (cont.isActive) cont.resumeWith(Result.success(null)) }
            .show()
        cont.invokeOnCancellation { d.dismiss() }
    }

    private fun statusText(error: String?) = text(14f, muted = true).apply {
        text = error.orEmpty()
        if (error != null) setTextColor(ERROR)
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun actionRow(button: View, spinner: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(button)
        addView(spinner, LinearLayout.LayoutParams(dp(32), dp(32)).apply { leftMargin = dp(14) })
    }

    private fun showForm(col: LinearLayout, form: LinearLayout) {
        col.addView(form, LinearLayout.LayoutParams(dp(if (isTv) 560 else 520).coerceAtMost(resources.displayMetrics.widthPixels - dp(28)), ViewGroup.LayoutParams.WRAP_CONTENT))
        content.removeAllViews()
        content.addView(scroll(col), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun onGo(e: EditText, action: () -> Unit) {
        e.imeOptions = EditorInfo.IME_ACTION_GO
        e.setOnEditorActionListener { _, a, _ ->
            if (a == EditorInfo.IME_ACTION_GO || a == EditorInfo.IME_ACTION_DONE) {
                action()
                true
            } else {
                false
            }
        }
    }

    private fun passwordField(form: LinearLayout, label: String, hint: String): EditText {
        val password = field(form, label, "", hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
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
        return password
    }

    private fun field(form: LinearLayout, label: String, value: String, hint: String, inputKind: Int): EditText {
        form.addView(text(14f, bold = true).apply {
            text = label
            setPadding(0, dp(10), 0, dp(4))
        })
        val e = EditText(this).apply {
            setText(value)
            this.hint = hint
            inputType = inputKind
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
        headerActions.addView(chip("Player") { SiloPlusPlayer.showChooser(this) })
        // Silo+ profiles: each person signs in as their own user, as in Infuse.
        MediaProfiles.remember(this, a)
        headerActions.addView(chip("👤 ${a.userName}") { profiles() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        tabsScroll.visibility = View.VISIBLE
        buildTabs()
        openTab("home")
        scope.launch {
            try {
                libraries = MediaApi.libraries(this@EmbyActivity, a).filter { it.optString("CollectionType").lowercase() !in HIDDEN_LIBRARIES }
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
            .setMessage("Sign out of ${acc?.serverName ?: service} on this device? Everyone saved in Profiles is signed out too.")
            .setPositiveButton("Sign out") { _, _ ->
                EmbyClient.signOut(this, kind)
                MediaProfiles.clear(this, kind)
                acc = null
                libraries = emptyList()
                showSignIn()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun expired() {
        if (acc == null) return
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
        val a = acc ?: return
        stack.clear()
        styleTabs(id)
        val page = when {
            id == "search" -> Page(id) { searchView(a) }
            id.startsWith("lib:") -> {
                val lib = libraries.firstOrNull { "lib:" + it.optString("Id") == id }
                if (lib != null) Page(id) { gridView(a, lib.optString("Id"), true, lib.optString("CollectionType").lowercase(), lib.optString("Name")) } else Page("home") { homeView(a) }
            }
            else -> Page("home") { homeView(a) }
        }
        push(page)
    }

    private fun push(page: Page) {
        stack += page
        render(page)
    }

    private fun render(page: Page) {
        activeSelection = null
        content.removeAllViews()
        content.addView(page.build(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ---------- home ----------

    private fun homeView(a: Account): View {
        val col = column()
        hero(col, a)
        row(col, a, "Continue watching", wide = true) { MediaApi.resume(this, a) }
        if (a.kind != EmbyClient.PLEX) row(col, a, "Next up", wide = true) { MediaApi.nextUp(this, a) }
        if (MediaApi.hasFavourites(a)) row(col, a, "♥ Favourites", wide = false) { MediaApi.favourites(this, a) }
        libraries.forEach { lib ->
            row(col, a, "Latest in ${lib.optString("Name")}", wide = false) { MediaApi.latest(this, a, lib.optString("Id")) }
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
    private fun row(col: LinearLayout, a: Account, title: String, wide: Boolean, load: suspend () -> List<JSONObject>) {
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
                load()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t)) expired()
                return@launch
            }
            if (list.isEmpty()) return@launch
            list.forEach { strip.addView(card(a, it, wide), cardLp(wide)) }
            box.visibility = View.VISIBLE
        }
    }

    /**
     * Infuse-style banner at the top of Home: a big backdrop of something to
     * watch (what you're in the middle of, then what's new), its name and
     * description, and Play. Turns every few seconds while it isn't focused.
     */
    @SuppressLint("SetTextI18n")
    private fun hero(col: LinearLayout, a: Account) {
        val frame = FrameLayout(this).apply {
            visibility = View.GONE
            background = rounded(p.surfaceElevated.toArgb(), 0, 16)
            clipToOutline = true
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Color.argb(235, 0, 0, 0), Color.argb(90, 0, 0, 0), Color.TRANSPARENT))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (isTv) 28 else 18), dp(12), dp(if (isTv) 28 else 18), dp(if (isTv) 22 else 16))
        }
        val kicker = text(12f, bold = true).apply { setTextColor(Color.argb(210, 255, 255, 255)); letterSpacing = 0.1f }
        val title = text(if (isTv) 28f else 22f, bold = true).apply {
            setTextColor(Color.WHITE)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val meta = text(13f).apply { setTextColor(Color.argb(220, 255, 255, 255)) }
        val overview = text(14f).apply {
            setTextColor(Color.argb(230, 255, 255, 255))
            maxLines = if (isTv) 3 else 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val playBtn = button("▶ Play") {}
        val infoBtn = button("ℹ Details") {}
        buttons.addView(playBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
        buttons.addView(infoBtn)
        info.addView(kicker)
        info.addView(title)
        info.addView(meta)
        info.addView(overview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        info.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        frame.addView(info, FrameLayout.LayoutParams(
            if (isTv) (resources.displayMetrics.widthPixels * 0.55f).toInt() else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START,
        ))
        col.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (isTv) 320 else 240)).apply { bottomMargin = dp(6) })

        scope.launch {
            val resume = runCatching { MediaApi.resume(this@EmbyActivity, a) }.getOrDefault(emptyList()).map { it to "CONTINUE WATCHING" }
            val newest = libraries.filter { it.optString("CollectionType").lowercase() in setOf("movies", "tvshows") }.take(2).flatMap { lib ->
                runCatching { MediaApi.latest(this@EmbyActivity, a, lib.optString("Id")) }.getOrDefault(emptyList()).take(4).map { it to "NEW IN ${lib.optString("Name").uppercase()}" }
            }
            val picks = (resume + newest).filter { MediaApi.image(a, it.first, Img.BACKDROP) != null }.distinctBy { it.first.optString("Id") }.take(6)
            if (picks.isEmpty()) return@launch
            fun show(pick: Pair<JSONObject, String>) {
                val item = pick.first
                val episode = item.optString("Type") == "Episode"
                kicker.text = pick.second
                title.text = if (episode) item.optString("SeriesName").ifBlank { item.optString("Name") } else item.optString("Name")
                meta.text = if (episode) episodeLabel(item) else meta(item)
                overview.text = item.optString("Overview").replace(Regex("<[^>]+>"), "")
                overview.visibility = if (overview.text.isNullOrBlank()) View.GONE else View.VISIBLE
                val resumeMs = (item.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000
                val playable = item.optString("Type") !in setOf("Series", "Season", "BoxSet") && !item.optBoolean("IsFolder")
                playBtn.text = if (playable && resumeMs > 0) "▶ Resume" else if (playable) "▶ Play" else "▶ Open"
                playBtn.setOnClickListener { if (playable) play(a, item, resume = true) else open(a, item) }
                infoBtn.setOnClickListener { open(a, item) }
                MediaApi.image(a, item, Img.BACKDROP)?.let { loadImage(img, it, a) }
            }
            show(picks[0])
            frame.visibility = View.VISIBLE
            var i = 0
            while (picks.size > 1) {
                delay(8_000)
                if (!frame.isAttachedToWindow) break
                if (frame.hasFocus()) continue
                i = (i + 1) % picks.size
                show(picks[i])
            }
        }
    }

    /** Trailers and extras under a title, plus online trailers the server knows of. */
    @SuppressLint("SetTextI18n")
    private fun extrasSection(col: LinearLayout, a: Account, item: JSONObject) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
        }
        box.addView(sectionTitle("Trailers and extras"))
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
        val online = MediaApi.onlineTrailers(item)
        online.forEach { (name, url) ->
            strip.addView(button("▶ $name (online)") {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {
                    Toast.makeText(this, "No app here can open $url", Toast.LENGTH_LONG).show()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10); gravity = Gravity.CENTER_VERTICAL })
        }
        if (online.isNotEmpty()) box.visibility = View.VISIBLE
        scope.launch {
            val extras = runCatching { MediaApi.extras(this@EmbyActivity, a, item.optString("Id")) }.getOrDefault(emptyList())
            if (extras.isEmpty()) return@launch
            extras.forEachIndexed { i, x -> strip.addView(extraCard(a, x), i, cardLp(true)) }
            box.visibility = View.VISIBLE
        }
    }

    @SuppressLint("SetTextI18n")
    private fun extraCard(a: Account, x: JSONObject): View {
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
        art.addView(text(22f).apply { text = "▶"; gravity = Gravity.CENTER }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        art.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        box.addView(art, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        box.addView(text(12f, bold = true).apply {
            text = x.optString("Name")
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(4), dp(2), 0)
        })
        box.addView(text(11f, muted = true).apply {
            text = listOfNotNull(x.optString("_extra").ifBlank { null }, x.optLong("RunTimeTicks").takeIf { it > 0 }?.let { runtime(it / 10_000) }).joinToString(" · ")
            setPadding(dp(2), 0, dp(2), 0)
        })
        focusStyle(box, 12, scale = true)
        box.setOnClickListener { play(a, x, resume = false) }
        (MediaApi.image(a, x, Img.WIDE) ?: MediaApi.image(a, x, Img.STILL))?.let { loadImage(img, it, a) }
        return box
    }

    /** Director and cast lines under the description. */
    private fun peopleLines(col: LinearLayout, item: JSONObject) {
        val (directors, cast) = MediaApi.people(item)
        directors?.let { d -> col.addView(text(14f, muted = true).apply { text = "Directed by $d"; setPadding(0, dp(10), 0, 0) }) }
        cast?.let { c -> col.addView(text(14f, muted = true).apply { text = "Starring $c"; setPadding(0, dp(4), 0, 0) }) }
    }

    private fun favouriteButton(a: Account, item: JSONObject): View? {
        if (!MediaApi.hasFavourites(a)) return null
        var fav = MediaApi.isFavourite(item)
        lateinit var b: TextView
        b = button(if (fav) "♥ Favourite" else "♡ Favourite") {
            val want = !fav
            scope.launch {
                try {
                    MediaApi.setFavourite(this@EmbyActivity, a, item.optString("Id"), want)
                    fav = want
                    b.text = if (fav) "♥ Favourite" else "♡ Favourite"
                    Toast.makeText(this@EmbyActivity, if (fav) "Added to Favourites" else "Removed from Favourites", Toast.LENGTH_SHORT).show()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Toast.makeText(this@EmbyActivity, "Couldn't update: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
        return b
    }

    // ---------- grids (libraries, folders, search) ----------

    private fun gridView(a: Account, parentId: String, library: Boolean, collectionType: String, title: String): View {
        val col = column()
        var sort = "name"
        val sorts = linkedMapOf("name" to "A–Z", "added" to "Recently added", "year" to "Year", "rating" to "Rating")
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
        var loaded = 0
        var filler: GridFiller? = null
        val sel = Selection(a)
        fun load(reset: Boolean) {
            if (reset) {
                loaded = 0
                grid.removeAllViews()
                filler = GridFiller(grid)
                sel.reset()
            }
            more.visibility = View.GONE
            status.text = "Loading…"
            scope.launch {
                try {
                    val (list, total) = MediaApi.browse(this@EmbyActivity, a, parentId, library, collectionType, sort, loaded, PAGE)
                    list.forEach { filler?.add(card(a, it, wide = false, sel = sel)) }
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
        sortRow.addView(chip("☑ Select") { sel.start() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        sel.reload = { load(true) }
        more.setOnClickListener { load(false) }
        load(true)
        return sel.around(scroll(col))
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

    /** This server's results, then the same search on every other server Silo+ is signed in to. */
    private fun searchView(a: Account): View {
        val others = EmbyClient.accounts(this).filter { it.kind != a.kind }
        val col = column()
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
                    val list = runCatching { MediaApi.search(this@EmbyActivity, other, q, episodes = false) }.getOrNull().orEmpty()
                    if (q != lastSearch || list.isEmpty()) return@launch
                    val filler = GridFiller(g)
                    list.forEach { filler.add(card(other, it, wide = false)) }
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
                    val list = MediaApi.search(this@EmbyActivity, a, q, episodes = true, limit = 60)
                    grid.removeAllViews()
                    val filler = GridFiller(grid)
                    list.forEach { filler.add(card(a, it, wide = false)) }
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
    private fun card(a: Account, item: JSONObject, wide: Boolean, sel: Selection? = null): View {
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
        val unplayed = ud?.optInt("UnplayedItemCount", 0) ?: 0
        if (ud?.optBoolean("Played") == true || unplayed > 0) {
            art.addView(text(11f, bold = true).apply {
                text = if (unplayed > 0) unplayed.toString() else "✓"
                setTextColor(p.onPrimary.toArgb())
                gravity = Gravity.CENTER
                background = rounded(p.primary.toArgb(), 0, 11)
                setPadding(dp(6), 0, dp(6), 0)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(22), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
        }
        val check = selectMark()
        if (sel != null) art.addView(check, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.START).apply { setMargins(dp(6), dp(6), 0, 0) })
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
        focusStyle(box, 12, scale = true)
        box.setOnClickListener { if (sel?.active == true) sel.toggle(item) else open(a, item) }
        box.setOnLongClickListener { if (sel?.active == true) sel.toggle(item) else options(a, item, sel); true }
        menuKey(box) { if (sel?.active == true) sel.toggle(item) else options(a, item, sel) }
        sel?.register(item) { active, on -> drawMark(check, art, active, on) }
        val url = MediaApi.image(a, item, if (wide) Img.WIDE else Img.POSTER)
            ?: if (!wide && type == "Episode") MediaApi.image(a, item, Img.STILL) else null
        if (url != null) loadImage(img, url, a)
        return box
    }

    private fun focusStyle(v: View, radius: Int, scale: Boolean = false) {
        val idle = rounded(Color.TRANSPARENT, Color.TRANSPARENT, radius)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x40), p.primary.toArgb(), radius, if (scale) 3 else 2)
        v.background = idle
        v.setOnFocusChangeListener { x, has ->
            x.background = if (has) focus else idle
            if (scale) x.animate().scaleX(if (has) 1.05f else 1f).scaleY(if (has) 1.05f else 1f).setDuration(120).start()
        }
    }

    private fun menuKey(v: View, action: () -> Unit) {
        v.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_INFO)) {
                action()
                true
            } else {
                false
            }
        }
    }

    private fun episodeLabel(item: JSONObject): String {
        val s = item.optInt("ParentIndexNumber", -1)
        val e = item.optInt("IndexNumber", -1)
        val code = if (s >= 0 && e >= 0) "S${s}E$e · " else if (e >= 0) "E$e · " else ""
        return code + item.optString("Name")
    }

    // ---------- opening things ----------

    /** Opens the item another screen asked for, over Home. */
    private fun openRequested(i: Intent?) {
        val a = acc ?: return
        val id = i?.getStringExtra(EXTRA_ITEM)?.takeIf { it.isNotEmpty() } ?: return
        i.removeExtra(EXTRA_ITEM)
        val playNow = i.getBooleanExtra(EXTRA_PLAY, false)
        i.removeExtra(EXTRA_PLAY)
        when (i.getStringExtra(EXTRA_TYPE)) {
            "Series" -> push(Page("series") { seriesView(a, id, null) })
            else -> {
                push(Page("item") { detailView(a, id) })
                // Home's Continue watching: carry on playing, with the page underneath for Back.
                if (playNow) {
                    scope.launch {
                        val item = runCatching { MediaApi.item(this@EmbyActivity, a, id) }.getOrNull() ?: return@launch
                        play(a, item, resume = true)
                    }
                }
            }
        }
    }

    private fun open(a: Account, item: JSONObject) {
        when (item.optString("Type")) {
            "Series" -> push(Page("series") { seriesView(a, item.optString("Id"), null) })
            "Season" -> push(Page("series") { seriesView(a, item.optString("SeriesId"), item.optString("Id")) })
            "Movie", "Episode", "Video", "MusicVideo", "Trailer", "TvChannel" -> push(Page("item") { detailView(a, item.optString("Id")) })
            else -> if (item.optBoolean("IsFolder")) {
                push(Page("folder") { gridView(a, item.optString("Id"), false, item.optString("CollectionType").lowercase(), item.optString("Name")) })
            } else {
                push(Page("item") { detailView(a, item.optString("Id")) })
            }
        }
    }

    private fun options(a: Account, item: JSONObject, sel: Selection? = null) {
        val playable = !item.optBoolean("IsFolder") && item.optString("Type") != "Series"
        val ud = item.optJSONObject("UserData")
        val played = ud?.optBoolean("Played") == true
        val resumeMs = (ud?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000
        val labels = mutableListOf<String>()
        if (playable) {
            labels += if (resumeMs > 0) "▶  Resume from ${clock(resumeMs)}" else "▶  Play"
            if (resumeMs > 0) labels += "↺  Play from the start"
        }
        labels += if (playable) "ℹ  Details and versions" else "ℹ  Details"
        labels += if (played) "○  Mark as unwatched" else "✓  Mark as watched"
        if (sel != null) labels += "☑  Select several…"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(item.optString("Name"))
            .setItems(labels.toTypedArray()) { _, which ->
                val l = labels[which]
                when {
                    l.startsWith("▶") -> play(a, item, resume = true)
                    l.startsWith("↺") -> play(a, item, resume = false)
                    l.startsWith("ℹ") -> if (playable) push(Page("item") { detailView(a, item.optString("Id")) }) else open(a, item)
                    l.startsWith("☑") -> sel?.start(item)
                    else -> setPlayed(a, item.optString("Id"), !played)
                }
            }
            .show()
    }

    private fun setPlayed(a: Account, id: String, played: Boolean) {
        scope.launch {
            try {
                MediaApi.setPlayed(this@EmbyActivity, a, id, played)
                Toast.makeText(this@EmbyActivity, if (played) "Marked as watched" else "Marked as unwatched", Toast.LENGTH_SHORT).show()
                stack.lastOrNull()?.let { render(it) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Toast.makeText(this@EmbyActivity, "Couldn't update: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- selecting several: watched, unwatched, delete (as in Plex and Emby) ----------

    /** The round tick on a card or episode while picking several. */
    private fun selectMark() = text(14f, bold = true).apply {
        gravity = Gravity.CENTER
        visibility = View.GONE
        setTextColor(p.onPrimary.toArgb())
    }

    private fun drawMark(mark: TextView, art: View, active: Boolean, on: Boolean) {
        mark.visibility = if (active) View.VISIBLE else View.GONE
        mark.text = if (on) "✓" else ""
        mark.background = if (on) rounded(p.primary.toArgb(), Color.WHITE, 13, 2) else rounded(0x66000000, Color.WHITE, 13, 2)
        art.alpha = if (active && !on) 0.75f else 1f
    }

    /**
     * Picking several cards or episodes on one page, then marking them all
     * watched or unwatched, or deleting them from the server. Long-press (or
     * the remote's Menu key) › Select several, or the page's Select chip,
     * starts it; tapping then picks and unpicks, and Back or Cancel ends it.
     * [around] puts the page under the bar of actions.
     */
    private inner class Selection(private val a: Account) {
        var active = false
            private set
        /** Runs after a change so the page shows the server's new state. */
        var reload: () -> Unit = {}
        private val picked = LinkedHashMap<String, JSONObject>()
        private val shown = LinkedHashMap<String, Pair<JSONObject, (Boolean, Boolean) -> Unit>>()
        private var busy = false
        private var plexDeletes: Boolean? = null

        private val count = text(15f, bold = true)
        private val all = chip("Select all") { selectAll() }
        private val watched = chip("✓ Watched") { mark(true) }
        private val unwatched = chip("○ Unwatched") { mark(false) }
        private val deleteChip = chip("🗑 Delete") { confirmDelete() }
        private val cancel = chip("Cancel") { end() }

        val bar: View = HorizontalScrollView(this@EmbyActivity).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            val row = LinearLayout(this@EmbyActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 16)
            }
            row.addView(count, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(12) })
            listOf(all, watched, unwatched, deleteChip, cancel).forEach {
                row.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
            deleteChip.setTextColor(ERROR)
            addView(row)
        }

        init {
            if (a.kind == EmbyClient.PLEX) {
                scope.launch { plexDeletes = runCatching { MediaApi.canDelete(this@EmbyActivity, a, JSONObject()) }.getOrDefault(false); update() }
            }
        }

        /** The page with the bar above it, kept in view while the page scrolls. */
        fun around(page: View): View = LinearLayout(this@EmbyActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            addView(page, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        /** A card or episode on the page, and how to draw it picked or not. */
        fun register(item: JSONObject, draw: (active: Boolean, on: Boolean) -> Unit) {
            val id = item.optString("Id").ifEmpty { return }
            shown[id] = item to draw
            draw(active, id in picked)
        }

        /** The page is about to show other items: forget the old ones and stop picking. */
        fun reset() {
            shown.clear()
            picked.clear()
            if (active) end()
        }

        fun start(first: JSONObject? = null) {
            if (!active) {
                active = true
                activeSelection = this
                shown.values.forEach { (item, draw) -> draw(true, item.optString("Id") in picked) }
            }
            first?.let { toggle(it) } ?: update()
            if (isTv) all.requestFocus()
        }

        fun end() {
            active = false
            picked.clear()
            if (activeSelection === this) activeSelection = null
            shown.values.forEach { (_, draw) -> draw(false, false) }
            update()
        }

        fun toggle(item: JSONObject) {
            val id = item.optString("Id").ifEmpty { return }
            if (picked.remove(id) == null) picked[id] = item
            shown[id]?.second?.invoke(true, id in picked)
            update()
        }

        private fun selectAll() {
            val everything = picked.size == shown.size && shown.isNotEmpty()
            picked.clear()
            if (!everything) shown.forEach { (id, v) -> picked[id] = v.first }
            shown.forEach { (id, v) -> v.second(true, id in picked) }
            update()
        }

        private fun deletable(): List<JSONObject> = when {
            a.kind == EmbyClient.PLEX -> if (plexDeletes == true) picked.values.toList() else emptyList()
            else -> picked.values.filter { it.optBoolean("CanDelete") }
        }

        private fun update() {
            bar.visibility = if (active) View.VISIBLE else View.GONE
            count.text = when (picked.size) {
                0 -> "Pick items"
                1 -> "1 selected"
                else -> "${picked.size} selected"
            }
            all.text = if (picked.size == shown.size && shown.isNotEmpty()) "Select none" else "Select all"
            val any = picked.isNotEmpty() && !busy
            watched.alpha = if (any) 1f else 0.5f
            unwatched.alpha = if (any) 1f else 0.5f
            // Only for an account the server lets delete (see MediaApi.canDelete).
            val canDelete = if (a.kind == EmbyClient.PLEX) plexDeletes == true else shown.values.any { it.first.optBoolean("CanDelete") }
            deleteChip.visibility = if (canDelete) View.VISIBLE else View.GONE
            deleteChip.alpha = if (any && deletable().isNotEmpty()) 1f else 0.5f
        }

        private fun mark(played: Boolean) {
            val items = picked.values.toList()
            if (items.isEmpty() || busy) return
            busy = true
            update()
            scope.launch {
                var failed = 0
                for (item in items) {
                    try {
                        MediaApi.setPlayed(this@EmbyActivity, a, item.optString("Id"), played)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        failed++
                    }
                }
                busy = false
                val done = items.size - failed
                val what = if (played) "watched" else "unwatched"
                Toast.makeText(
                    this@EmbyActivity,
                    if (failed == 0) "Marked ${plural(done)} as $what" else "Marked ${plural(done)} as $what; $failed couldn't be changed",
                    Toast.LENGTH_SHORT,
                ).show()
                end()
                reload()
            }
        }

        private fun confirmDelete() {
            if (busy || picked.isEmpty()) return
            val items = deletable()
            if (items.isEmpty()) {
                Toast.makeText(this@EmbyActivity, "Your ${EmbyClient.label(a.kind)} account isn't allowed to delete these", Toast.LENGTH_LONG).show()
                return
            }
            val skipped = picked.size - items.size
            val names = items.take(5).joinToString("\n") { "• " + (if (it.optString("Type") == "Episode") episodeLabel(it) else it.optString("Name")) } +
                if (items.size > 5) "\n…and ${items.size - 5} more" else ""
            val msg = "$names\n\nThis deletes the files from ${a.serverName}'s disk for everyone who uses it, not just from this device. It can't be undone." +
                if (skipped > 0) "\n\n$skipped of the items you picked can't be deleted with your account and are left alone." else ""
            AlertDialog.Builder(this@EmbyActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Delete ${plural(items.size)} from ${EmbyClient.label(a.kind)}?")
                .setMessage(msg)
                .setPositiveButton("Delete") { _, _ -> deleteAll(items) }
                .setNegativeButton("Cancel", null)
                .show()
                // Cancel first, so a stray press of OK on a remote deletes nothing.
                .getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }

        private fun deleteAll(items: List<JSONObject>) {
            busy = true
            update()
            scope.launch {
                var failed = 0
                var refused = false
                for (item in items) {
                    try {
                        MediaApi.delete(this@EmbyActivity, a, item.optString("Id"))
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        failed++
                        if (t.message == "HTTP 401" || t.message == "HTTP 403") refused = true
                    }
                }
                busy = false
                val done = items.size - failed
                val msg = when {
                    failed == 0 -> "Deleted ${plural(done)}"
                    refused && a.kind == EmbyClient.PLEX -> "Plex refused to delete $failed: only the server owner can, with Allow media deletion on in Plex's Settings › Library"
                    refused -> "${EmbyClient.label(a.kind)} refused to delete $failed: your user needs permission to delete media on the server"
                    else -> "Deleted ${plural(done)}; $failed couldn't be deleted"
                }
                Toast.makeText(this@EmbyActivity, msg, Toast.LENGTH_LONG).show()
                end()
                reload()
            }
        }

        private fun plural(n: Int) = if (n == 1) "1 item" else "$n items"
    }

    // ---------- details ----------

    private fun backdrop(col: LinearLayout, a: Account, item: JSONObject, still: Boolean): ImageView? {
        val url = (if (still) MediaApi.image(a, item, Img.STILL) else null) ?: MediaApi.image(a, item, Img.BACKDROP) ?: return null
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(p.surfaceElevated.toArgb(), 0, 14)
            clipToOutline = true
        }
        col.addView(img, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (isTv) 210 else 180)).apply { bottomMargin = dp(12) })
        loadImage(img, url, a)
        return img
    }

    private fun meta(item: JSONObject, extra: String? = null): String = listOfNotNull(
        item.optInt("ProductionYear").takeIf { it > 0 }?.toString(),
        item.optLong("RunTimeTicks").takeIf { it > 0 }?.let { runtime(it / 10_000) },
        item.optString("OfficialRating").ifBlank { null },
        item.optDouble("CommunityRating", 0.0).takeIf { it > 0 }?.let { "★ %.1f".format(it) },
        item.optJSONArray("Genres")?.let { g -> (0 until g.length()).joinToString(", ") { g.optString(it) } }?.ifBlank { null },
        extra,
    ).joinToString("  ·  ")

    @SuppressLint("SetTextI18n")
    private fun detailView(a: Account, id: String): View {
        val col = column()
        val status = text(14f, muted = true).apply { text = "Loading…" }
        col.addView(status)
        scope.launch {
            val item = try {
                MediaApi.item(this@EmbyActivity, a, id)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t)) expired() else status.text = "Couldn't load: ${t.message}"
                return@launch
            }
            col.removeAllViews()
            val isEpisode = item.optString("Type") == "Episode"
            backdrop(col, a, item, still = isEpisode)
            if (isEpisode) col.addView(text(15f, muted = true).apply { text = item.optString("SeriesName") })
            col.addView(text(if (isTv) 26f else 22f, bold = true).apply {
                text = if (isEpisode) episodeLabel(item) else item.optString("Name")
            })
            val m = meta(item)
            if (m.isNotEmpty()) col.addView(text(14f, muted = true).apply { text = m; setPadding(0, dp(4), 0, 0) })
            val ud = item.optJSONObject("UserData")
            val resumeMs = (ud?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000
            val played = ud?.optBoolean("Played") == true
            val actions = LinearLayout(this@EmbyActivity).apply { orientation = LinearLayout.HORIZONTAL }
            fun gap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) }
            val first = button(if (resumeMs > 0) "▶ Resume from ${clock(resumeMs)}" else "▶ Play") { play(a, item, resume = true) }
            actions.addView(first, gap())
            if (resumeMs > 0) actions.addView(button("↺ From the start") { play(a, item, resume = false) }, gap())
            actions.addView(button(if (played) "○ Unwatched" else "✓ Watched") { setPlayed(a, item.optString("Id"), !played) }, gap())
            favouriteButton(a, item)?.let { actions.addView(it, gap()) }
            if (isEpisode && item.optString("SeriesId").isNotEmpty()) {
                actions.addView(button("All episodes") { push(Page("series") { seriesView(a, item.optString("SeriesId"), item.optString("SeasonId").ifBlank { null }) }) })
            }
            col.addView(HorizontalScrollView(this@EmbyActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(actions)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14); bottomMargin = dp(12) })
            // More than one file: pick which to play.
            val versions = MediaApi.versions(item)
            if (versions.size > 1) {
                col.addView(sectionTitle("Versions"))
                versions.forEachIndexed { i, v ->
                    val r = sourceRow(a.kind, MediaApi.versionLabel(a, v), if (resumeMs > 0) "Resumes at ${clock(resumeMs)}" else null) {
                        play(a, item, resume = true, version = i)
                    }
                    r.setOnLongClickListener { play(a, item, resume = false, version = i); true }
                    col.addView(r, rowLp())
                }
            }
            item.optString("Overview").takeIf { it.isNotBlank() }?.let { o ->
                col.addView(text(15f).apply { text = o.replace(Regex("<[^>]+>"), ""); setPadding(0, dp(8), 0, 0) })
            }
            peopleLines(col, item)
            if (!isEpisode) extrasSection(col, a, item)
            if (isTv) first.requestFocus()
        }
        return scroll(col)
    }

    @SuppressLint("SetTextI18n")
    private fun seriesView(a: Account, seriesId: String, seasonId: String?): View {
        val col = column()
        val sel = Selection(a)
        val status = text(14f, muted = true).apply { text = "Loading…" }
        col.addView(status)
        scope.launch {
            val (series, seasons) = try {
                MediaApi.item(this@EmbyActivity, a, seriesId) to MediaApi.seasons(this@EmbyActivity, a, seriesId)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t)) expired() else status.text = "Couldn't load: ${t.message}"
                return@launch
            }
            col.removeAllViews()
            backdrop(col, a, series, still = false)
            col.addView(text(if (isTv) 26f else 22f, bold = true).apply { text = series.optString("Name") })
            val m = listOfNotNull(
                series.optInt("ProductionYear").takeIf { it > 0 }?.toString(),
                series.optString("OfficialRating").ifBlank { null },
                series.optDouble("CommunityRating", 0.0).takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                "${seasons.size} season" + if (seasons.size == 1) "" else "s",
                "on ${EmbyClient.label(a.kind)} · ${a.serverName}",
            ).joinToString("  ·  ")
            col.addView(text(14f, muted = true).apply { text = m; setPadding(0, dp(4), 0, dp(8)) })
            val playNext = button("▶ Play") {}
            val seriesActions = LinearLayout(this@EmbyActivity).apply { orientation = LinearLayout.HORIZONTAL }
            seriesActions.addView(playNext, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
            favouriteButton(a, series)?.let { seriesActions.addView(it) }
            col.addView(seriesActions, wrap())
            playNext.visibility = View.GONE
            scope.launch {
                runCatching { MediaApi.nextUp(this@EmbyActivity, a, seriesId).firstOrNull() }.getOrNull()?.let { next ->
                    val resume = (next.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L) > 0
                    playNext.text = (if (resume) "▶ Resume " else "▶ Play ") + episodeLabel(next)
                    playNext.setOnClickListener { play(a, next, resume = true) }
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
            val (_, cast) = MediaApi.people(series)
            cast?.let { c -> col.addView(text(13f, muted = true).apply { text = "Starring $c"; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, 0, 0, dp(8)) }) }
            extrasSection(col, a, series)
            val seasonRow = LinearLayout(this@EmbyActivity).apply { orientation = LinearLayout.HORIZONTAL }
            col.addView(HorizontalScrollView(this@EmbyActivity).apply { isHorizontalScrollBarEnabled = false; addView(seasonRow) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(8) })
            val episodes = LinearLayout(this@EmbyActivity).apply { orientation = LinearLayout.VERTICAL }
            col.addView(episodes, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            var job: Job? = null
            fun showSeason(season: JSONObject) {
                for (i in 0 until seasonRow.childCount) styleChip(seasonRow.getChildAt(i) as TextView, seasonRow.getChildAt(i).tag == season.optString("Id"))
                sel.reset()
                sel.reload = { showSeason(season) }
                episodes.removeAllViews()
                episodes.addView(text(14f, muted = true).apply { text = "Loading episodes…" })
                job?.cancel()
                job = scope.launch {
                    val list = try {
                        MediaApi.episodes(this@EmbyActivity, a, seriesId, season.optString("Id"))
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        episodes.removeAllViews()
                        episodes.addView(text(14f, muted = true).apply { text = "Couldn't load episodes: ${t.message}" })
                        return@launch
                    }
                    episodes.removeAllViews()
                    if (list.isEmpty()) episodes.addView(text(14f, muted = true).apply { text = "No episodes in this season" })
                    list.forEach { ep -> episodes.addView(episodeRow(a, ep, sel), rowLp()) }
                }
            }
            seasons.forEach { s ->
                seasonRow.addView(chip(s.optString("Name")) { showSeason(s) }.apply { tag = s.optString("Id") },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
            if (seasons.isNotEmpty()) {
                seasonRow.addView(chip("☑ Select") { sel.start() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
            }
            val start = seasons.firstOrNull { it.optString("Id") == seasonId }
                ?: seasons.firstOrNull { it.optJSONObject("UserData")?.optBoolean("Played") != true && it.optInt("IndexNumber") > 0 }
                ?: seasons.firstOrNull()
            if (start != null) showSeason(start) else col.addView(text(14f, muted = true).apply { text = "No seasons yet" })
        }
        return sel.around(scroll(col))
    }

    @SuppressLint("SetTextI18n")
    private fun episodeRow(a: Account, ep: JSONObject, sel: Selection? = null): View {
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
        val check = selectMark()
        if (sel != null) art.addView(check, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.START).apply { setMargins(dp(6), dp(6), 0, 0) })
        row.addView(art, LinearLayout.LayoutParams(w, w * 9 / 16))
        MediaApi.image(a, ep, Img.STILL)?.let { loadImage(img, it, a) }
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
        val versions = MediaApi.versions(ep).size
        val m = listOfNotNull(
            ep.optLong("RunTimeTicks").takeIf { it > 0 }?.let { runtime(it / 10_000) },
            (ud?.optLong("PlaybackPositionTicks") ?: 0L).takeIf { it > 0 }?.let { "stopped at ${clock(it / 10_000)}" },
            if (versions > 1) "$versions versions" else null,
        ).joinToString("  ·  ")
        if (m.isNotEmpty()) texts.addView(text(12f, muted = true).apply { text = m })
        ep.optString("Overview").takeIf { it.isNotBlank() }?.let { o ->
            texts.addView(text(13f, muted = true).apply {
                text = o.replace(Regex("<[^>]+>"), "")
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        focusStyle(row, 12)
        // With more than one version, open the episode so one can be picked.
        row.setOnClickListener {
            when {
                sel?.active == true -> sel.toggle(ep)
                versions > 1 -> push(Page("item") { detailView(a, ep.optString("Id")) })
                else -> play(a, ep, resume = true)
            }
        }
        row.setOnLongClickListener { if (sel?.active == true) sel.toggle(ep) else options(a, ep, sel); true }
        menuKey(row) { if (sel?.active == true) sel.toggle(ep) else options(a, ep, sel) }
        sel?.register(ep) { active, on -> drawMark(check, art, active, on) }
        return row
    }

    // ---------- the title page: one movie or show, every place it is ----------

    /**
     * [spec]: {name, year, type: "movie"|"show", sources: [{kind, id}]}.
     * kind is "silo" for Silo's own library, otherwise a server.
     */
    @SuppressLint("SetTextI18n")
    private fun showTitle(spec: JSONObject) {
        val isShow = spec.optString("type") == "show"
        headerBadge.visibility = View.GONE
        headerTitle.text = spec.optString("name") + (spec.optInt("year").takeIf { it > 0 }?.let { " ($it)" } ?: "")
        tabsScroll.visibility = View.GONE
        val page = Page("title") {
            val col = column()
            val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(top)
            val metaLine = text(14f, muted = true).apply { text = if (isShow) "TV show" else "Movie" }
            top.addView(metaLine)
            val overview = text(15f).apply { visibility = View.GONE; setPadding(0, dp(8), 0, 0) }
            top.addView(overview)
            col.addView(sectionTitle(if (isShow) "Watch on" else "Sources"))
            col.addView(text(13f, muted = true).apply {
                text = if (isShow) "Pick where to watch it." else "Pick a source to play. Hold it (or press Menu) to play from the start."
                setPadding(0, 0, 0, dp(6))
            })
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            var filledTop = false
            var focused = false
            fun focusFirst(v: View) {
                if (isTv && !focused) {
                    focused = true
                    v.requestFocus()
                }
            }
            val sources = spec.optJSONArray("sources") ?: JSONArray()
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                val k = s.optString("kind")
                val id = s.optString("id")
                if (k == MediaServerBadge.SILO) {
                    val r = sourceRow(MediaServerBadge.SILO, "Silo", "Open in Silo, with its own versions and player") { openInSilo(id) }
                    list.addView(r, rowLp())
                    focusFirst(r)
                    continue
                }
                val a = EmbyClient.account(this, k) ?: continue
                val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                holder.addView(text(13f, muted = true).apply { text = "Checking ${EmbyClient.label(k)} · ${a.serverName}…"; setPadding(dp(8), dp(6), 0, dp(6)) })
                list.addView(holder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                scope.launch {
                    val item = try {
                        MediaApi.item(this@EmbyActivity, a, id)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        holder.removeAllViews()
                        holder.addView(sourceRow(k, "${EmbyClient.label(k)} · ${a.serverName}", "Couldn't reach it: ${t.message}") {}, rowLp())
                        return@launch
                    }
                    if (!filledTop) {
                        filledTop = true
                        val img = backdrop(top, a, item, still = false)
                        if (img != null) {
                            top.removeView(img)
                            top.addView(img, 0)
                        }
                        metaLine.text = meta(item, if (isShow) "TV show" else null)
                        item.optString("Overview").takeIf { it.isNotBlank() }?.let { o ->
                            overview.text = o.replace(Regex("<[^>]+>"), "")
                            overview.maxLines = if (isTv) 4 else 6
                            overview.ellipsize = TextUtils.TruncateAt.END
                            overview.visibility = View.VISIBLE
                        }
                    }
                    holder.removeAllViews()
                    val where = "${EmbyClient.label(k)} · ${a.serverName}"
                    if (isShow) {
                        val unplayed = item.optJSONObject("UserData")?.optInt("UnplayedItemCount", 0) ?: 0
                        val r = sourceRow(k, where, if (unplayed > 0) "$unplayed unwatched episodes" else "Seasons and episodes") {
                            push(Page("series") { seriesView(a, item.optString("Id"), null) })
                        }
                        holder.addView(r, rowLp())
                        focusFirst(r)
                    } else {
                        val versions = MediaApi.versions(item)
                        val resumeMs = (item.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000
                        val resumeText = if (resumeMs > 0) "  ·  resumes at ${clock(resumeMs)}" else ""
                        if (versions.isEmpty()) holder.addView(sourceRow(k, where, "No playable file") {}, rowLp())
                        versions.forEachIndexed { vi, v ->
                            val r = sourceRow(k, where, MediaApi.versionLabel(a, v) + resumeText) { play(a, item, resume = true, version = vi) }
                            r.setOnLongClickListener { play(a, item, resume = false, version = vi); true }
                            menuKey(r) { play(a, item, resume = false, version = vi) }
                            holder.addView(r, rowLp())
                            focusFirst(r)
                        }
                    }
                }
            }
            scroll(col)
        }
        push(page)
    }

    private fun openInSilo(contentId: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("silo://item/$contentId")).setPackage(packageName))
        }.onFailure { Toast.makeText(this, "Couldn't open it in Silo", Toast.LENGTH_SHORT).show() }
    }

    private fun sectionTitle(t: String) = text(18f, bold = true).apply {
        text = t
        setPadding(0, dp(16), 0, dp(4))
    }

    private fun rowLp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }

    /** One place to watch: server badge, where, and what (version, quality, size). */
    private fun sourceRow(k: String, title: String, detail: String?, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        row.addView(MediaServerBadge.view(this, k, dp(28)), LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(12) })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(15f, bold = true).apply { text = title; maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        if (!detail.isNullOrBlank()) texts.addView(text(13f, muted = true).apply { text = detail; maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text(18f, bold = true).apply { text = "›"; setTextColor(p.primary.toArgb()) })
        val idle = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 12)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x40), p.primary.toArgb(), 12, 2)
        row.background = idle
        row.setOnFocusChangeListener { v, has -> v.background = if (has) focus else idle }
        row.setOnClickListener { onClick() }
        return row
    }

    // ---------- playback ----------

    /**
     * Plays [item] (its [version], when it has several) in the Silo+ player.
     * An episode brings the rest of its season along, so Next and the end of
     * an episode carry on to the next one.
     */
    private fun play(a: Account, item: JSONObject, resume: Boolean, version: Int = 0) {
        Toast.makeText(this, "Starting ${item.optString("Name")}…", Toast.LENGTH_SHORT).show()
        scope.launch {
            try {
                val id = item.optString("Id")
                var list: List<JSONObject> = emptyList()
                if (item.optString("Type") == "Episode" && item.optString("SeriesId").isNotEmpty() && item.optString("SeasonId").isNotEmpty()) {
                    list = MediaApi.episodes(this@EmbyActivity, a, item.optString("SeriesId"), item.optString("SeasonId"))
                }
                if (list.none { it.optString("Id") == id }) list = listOf(MediaApi.item(this@EmbyActivity, a, id))
                val items = JSONArray()
                var index = 0
                // Silo+: Emby / Plex player (server converts audio), Silo+ player, or another app.
                val player = SiloPlusPlayer.mode(this@EmbyActivity)
                list.forEach { ep ->
                    val versions = MediaApi.versions(ep)
                    if (versions.isEmpty()) return@forEach
                    val isChosen = ep.optString("Id") == id
                    val v = if (isChosen) versions.getOrElse(version) { versions[0] } else versions[0]
                    if (isChosen) index = items.length()
                    val startMs = if (isChosen && resume) (ep.optJSONObject("UserData")?.optLong("PlaybackPositionTicks") ?: 0L) / 10_000 else 0L
                    val name = if (ep.optString("Type") == "Episode") ep.optString("SeriesName") + " — " + episodeLabel(ep) else ep.optString("Name")
                    items.put(
                        JSONObject()
                            .put("type", "movie")
                            .put("id", ep.optString("Id"))
                            .put("name", name)
                            .put(
                                "url",
                                if (player == SiloPlusPlayer.SERVER) MediaApi.convertedUrl(this@EmbyActivity, a, ep, v, versions.indexOf(v))
                                else MediaApi.streamUrl(this@EmbyActivity, a, ep, v),
                            )
                            .put("start", startMs)
                            .put("emby", MediaApi.reportSpec(a, ep, v)),
                    )
                }
                if (items.length() == 0) {
                    Toast.makeText(this@EmbyActivity, "${EmbyClient.label(a.kind)} has no playable file for this", Toast.LENGTH_LONG).show()
                    return@launch
                }
                refreshOnResume = true
                if (player == SiloPlusPlayer.EXTERNAL) {
                    val chosen = items.getJSONObject(index)
                    SiloPlusPlayer.openExternal(this@EmbyActivity, chosen.optString("url"), chosen.optString("name"), chosen.optLong("start"))
                    return@launch
                }
                LiveTvPlayerActivity.start(this@EmbyActivity, JSONObject().put("base", a.api).put("items", items).put("index", index).toString())
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (isAuthError(t) && a.kind == kind && acc != null) expired() else Toast.makeText(this@EmbyActivity, "Can't play: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- images ----------

    private fun loadImage(view: ImageView, url: String, a: Account) {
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
                        if (a.kind != EmbyClient.PLEX) c.setRequestProperty("X-Emby-Token", a.token)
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
        private const val ERROR = 0xFFFF8A80.toInt()
        private val HIDDEN_LIBRARIES = setOf("music", "books", "audiobooks", "photos", "livetv", "playlists")

        private const val EXTRA_KIND = "kind"
        private const val EXTRA_ITEM = "item"
        private const val EXTRA_TYPE = "type"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PLAY = "play"

        /** Posters and stills, shared across opens of this screen. */
        private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }

        fun start(context: Context, kind: String = EmbyClient.EMBY) {
            context.startActivity(Intent(context, EmbyActivity::class.java).apply {
                putExtra(EXTRA_KIND, kind)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        /** Opens one movie or show on a server; [play] also resumes playing it. */
        fun open(context: Context, kind: String, itemId: String, type: String, play: Boolean = false) {
            context.startActivity(Intent(context, EmbyActivity::class.java).apply {
                putExtra(EXTRA_KIND, kind)
                putExtra(EXTRA_ITEM, itemId)
                putExtra(EXTRA_TYPE, type)
                putExtra(EXTRA_PLAY, play)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        /** Opens the title page: one movie or show with every source it has (see [showTitle]). */
        fun openTitle(context: Context, spec: JSONObject) {
            context.startActivity(Intent(context, EmbyActivity::class.java).apply {
                putExtra(EXTRA_TITLE, spec.toString())
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }
}
