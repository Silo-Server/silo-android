package org.siloserver.silo.common.vpn

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.plus.SiloPlusThemes

/**
 * Silo+ VPN page (phone and TV): VPN account (username and password), the
 * connection, and your WireGuard / OpenVPN server files. Opened from Settings
 * and from the sign-in pages.
 */
class VpnActivity : Activity() {
    private val scope = MainScope()
    private val p get() = SiloPlusThemes.p
    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }

    private lateinit var stateView: TextView
    private lateinit var serverView: TextView
    private lateinit var detailView: TextView
    private lateinit var ipView: TextView
    private lateinit var mainButton: TextView
    private lateinit var accountBox: LinearLayout
    private lateinit var serversBox: LinearLayout
    private lateinit var openVpnNote: LinearLayout

    private var pending: SiloVpn.Profile? = null
    private var ipJob: Job? = null
    private var lastPhase: SiloVpn.Phase? = null
    private var lastChanges = -1
    private var lastAccount: String? = "?"

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(this@VpnActivity, bold) ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun rounded(fill: Int, stroke: Int, radius: Int, width: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(width), stroke)
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 18)
    }

    /** A focusable button that shows focus on a TV remote. */
    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit) = text(if (primary) 17f else 15f, bold = true).apply {
        text = label
        gravity = Gravity.CENTER
        val fill = if (primary) p.primary.toArgb() else p.surfaceElevated.toArgb()
        val edge = if (primary) p.primary.toArgb() else p.border.toArgb()
        setTextColor(if (primary) p.onPrimary.toArgb() else p.text.toArgb())
        setPadding(dp(18), dp(if (primary) 13 else 10), dp(18), dp(if (primary) 13 else 10))
        background = rounded(fill, edge, 24)
        isClickable = true
        isFocusable = true
        setOnFocusChangeListener { v, focused ->
            v.scaleX = if (focused) 1.04f else 1f
            v.scaleY = if (focused) 1.04f else 1f
            (v.background as? GradientDrawable)?.setStroke(dp(if (focused) 3 else 1), if (focused) p.text.toArgb() else edge)
        }
        setOnClickListener { onClick() }
    }

    private fun field(hint: String, kind: Int) = EditText(this).apply {
        this.hint = hint
        inputType = kind
        setSingleLine(true)
        setTextColor(p.text.toArgb())
        setHintTextColor(p.secondaryText.toArgb())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(p.page.toArgb(), p.border.toArgb(), 12)
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) marginStart = dp(10)
            })
        }
    }

    private fun LinearLayout.add(v: View, top: Int = 10, fill: Boolean = true) = addView(
        v,
        LinearLayout.LayoutParams(if (fill) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(top) },
    )

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (isTv) {
                val inset = SiloPlusThemes.insetFraction
                val dm = resources.displayMetrics
                val side = (dm.widthPixels * inset).toInt() + dp(64)
                setPadding(side, (dm.heightPixels * inset).toInt() + dp(28), side, dp(28))
            } else {
                setPadding(dp(18), dp(18), dp(18), dp(24))
            }
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.page.toArgb())
            fitsSystemWindows = true
            addView(col)
        })

        col.add(text(if (isTv) 30f else 24f, bold = true).apply { text = "VPN" }, 0)
        col.add(text(15f, muted = true).apply {
            text = "Sign in with your VPN username and password, add your WireGuard or OpenVPN server files, " +
                "then connect. Everything on this ${if (isTv) "TV" else "phone"} goes through the VPN while it's on."
        }, 6)

        // Connection
        val status = card()
        status.add(text(13f, muted = true).apply { text = "CONNECTION"; letterSpacing = 0.14f }, 0)
        stateView = text(if (isTv) 34f else 28f, bold = true)
        status.add(stateView, 4)
        serverView = text(16f)
        status.add(serverView, 2)
        detailView = text(14f, muted = true)
        status.add(detailView, 4)
        ipView = text(14f, muted = true)
        status.add(ipView, 2)
        mainButton = button("Connect", primary = true) { mainAction() }
        status.add(mainButton, 14)
        col.add(status, 18)

        // VPN account
        col.add(text(17f, bold = true).apply { text = "VPN account" }, 24)
        accountBox = card()
        col.add(accountBox, 8)

        // Servers
        col.add(text(17f, bold = true).apply { text = "Servers" }, 24)
        serversBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.add(serversBox, 4)
        col.add(text(14f, muted = true).apply {
            text = "Add the .conf (WireGuard) or .ovpn (OpenVPN) files from your VPN shop. A .zip of several works too."
        }, 14)
        val adds = LinearLayout(this).apply { orientation = if (isTv) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        listOf(
            button("Add a file") { pickFile() },
            button("Add from a link") { askLink() },
            button("Paste a config") { askPaste() },
        ).forEachIndexed { i, b ->
            adds.addView(b, LinearLayout.LayoutParams(
                if (isTv) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (i > 0) { if (isTv) marginStart = dp(10) else topMargin = dp(8) }
            })
        }
        col.add(adds, 10)
        if (isTv) {
            col.add(text(13f, muted = true).apply {
                text = "Easier on your phone: add your servers and sign in on Silo+ for phone, then on this TV open " +
                    "the profile menu › Set up from phone. Your VPN comes across with your other settings."
            }, 10)
        }

        // OpenVPN helper, shown when an OpenVPN server is saved but the app isn't installed.
        openVpnNote = card()
        col.add(openVpnNote, 18)

        col.add(text(13f, muted = true).apply {
            text = "WireGuard runs inside Silo+. OpenVPN servers run through the free OpenVPN for Android app, " +
                "which Silo+ starts and stops for you with your username and password filled in. " +
                "Your files and password are stored encrypted on this device."
        }, 22)

        render(force = true)
        mainButton.requestFocus()
        scope.launch { SiloVpn.refresh(this@VpnActivity) }
        // Keeps the time and traffic fresh, and picks up changes from OpenVPN.
        scope.launch {
            while (isActive) {
                delay(1000)
                render()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        render(force = true)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ---------- showing state ----------

    @SuppressLint("SetTextI18n")
    private fun render(force: Boolean = false) {
        val phase = SiloVpn.phase
        val active = SiloVpn.profile(this, SiloVpn.activeId)
        val last = SiloVpn.lastProfile(this)
        stateView.text = when (phase) {
            SiloVpn.Phase.CONNECTED -> "Connected"
            SiloVpn.Phase.CONNECTING -> "Connecting…"
            SiloVpn.Phase.DISCONNECTING -> "Disconnecting…"
            SiloVpn.Phase.OFF -> "Off"
        }
        stateView.setTextColor(if (phase == SiloVpn.Phase.CONNECTED) p.primary.toArgb() else p.text.toArgb())
        serverView.text = when {
            active != null -> "${active.name} · ${typeLabel(active.type)}"
            last != null -> "Ready: ${last.name} · ${typeLabel(last.type)}"
            else -> "No servers yet"
        }
        val details = ArrayList<String>()
        if (phase == SiloVpn.Phase.CONNECTED && SiloVpn.connectedAt > 0) {
            details += "On for " + elapsed((SystemClock.elapsedRealtime() - SiloVpn.connectedAt) / 1000)
        }
        SiloVpn.traffic(this)?.let { (rx, tx) ->
            details += "↓ ${bytes(rx)}  ↑ ${bytes(tx)}"
            if (rx == 0L && SiloVpn.connectedAt > 0 && SystemClock.elapsedRealtime() - SiloVpn.connectedAt > 15_000) {
                details += "No reply from the server yet. Check the file, or try another server."
            }
        }
        SiloVpn.message?.let { details += it }
        detailView.text = details.joinToString("\n")
        detailView.visibility = if (details.isEmpty()) View.GONE else View.VISIBLE
        mainButton.text = when (phase) {
            SiloVpn.Phase.CONNECTED, SiloVpn.Phase.CONNECTING -> "Disconnect"
            SiloVpn.Phase.DISCONNECTING -> "Disconnecting…"
            SiloVpn.Phase.OFF -> last?.let { "Connect to ${it.name}" } ?: "Add a server below"
        }
        if (phase != lastPhase) {
            lastPhase = phase
            checkIp(if (phase == SiloVpn.Phase.CONNECTED) 1500 else 0)
        }
        val changes = SiloVpn.changes.intValue
        if (force || changes != lastChanges) {
            lastChanges = changes
            // Only when the account itself changed, so a half-typed sign-in isn't wiped.
            val account = SiloVpn.userName(this) + "|" + (SiloVpn.credentials(this) != null)
            if (force || account != lastAccount) {
                lastAccount = account
                renderAccount()
            }
            renderServers()
            renderOpenVpnNote()
        }
    }

    private fun checkIp(after: Long) {
        ipJob?.cancel()
        ipView.text = "Checking your IP address…"
        ipJob = scope.launch {
            delay(after)
            val ip = SiloVpn.publicIp()
            ipView.text = if (ip == null) "Couldn't check your IP address" else "Websites see you as $ip"
        }
    }

    private fun typeLabel(type: String) = if (type == SiloVpn.WIREGUARD) "WireGuard" else "OpenVPN"

    private fun elapsed(s: Long) = when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m ${s % 60}s"
        else -> "${s / 3600}h ${(s % 3600) / 60}m"
    }

    private fun bytes(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
        else -> "%.2f GB".format(b / 1073741824.0)
    }

    @SuppressLint("SetTextI18n")
    private fun renderAccount() {
        accountBox.removeAllViews()
        val user = SiloVpn.userName(this)
        if (user != null && SiloVpn.credentials(this) != null) {
            accountBox.add(text(16f, bold = true).apply { text = "Signed in as $user" }, 0)
            accountBox.add(text(14f, muted = true).apply {
                text = "Used for OpenVPN servers that ask for a username and password. WireGuard files carry their own keys."
            }, 4)
            accountBox.add(row(
                button("Change") { showSignInForm(user) },
                button("Sign out") {
                    SiloVpn.signOut(this)
                    toast("Signed out of your VPN account")
                },
            ), 12, fill = false)
        } else {
            showSignInForm(null)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showSignInForm(current: String?) {
        accountBox.removeAllViews()
        accountBox.add(text(14f, muted = true).apply {
            text = "Your VPN shop username and password (not your Silo sign-in)."
        }, 0)
        val user = field("VPN username", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS).apply { setText(current.orEmpty()) }
        val pass = field("VPN password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        accountBox.add(user, 10)
        accountBox.add(pass, 8)
        val error = text(14f).apply { setTextColor(0xFFFF8A80.toInt()); visibility = View.GONE }
        val buttons = mutableListOf<View>(
            button("Sign in", primary = true) {
                try {
                    SiloVpn.signIn(this, user.text.toString(), pass.text.toString())
                    toast("Signed in as ${user.text.toString().trim()}")
                    renderAccount()
                } catch (t: Throwable) {
                    error.text = t.message
                    error.visibility = View.VISIBLE
                }
            },
        )
        if (current != null) buttons += button("Cancel") { renderAccount() }
        accountBox.add(row(*buttons.toTypedArray()), 12, fill = false)
        accountBox.add(error, 8)
        (if (current == null) user else pass).requestFocus()
    }

    @SuppressLint("SetTextI18n")
    private fun renderServers() {
        // Rows are rebuilt; put the remote's focus back on the same one.
        val focusedTag = serversBox.findFocus()?.let { f -> (f.tag ?: (f.parent as? View)?.tag) as? String }
        serversBox.removeAllViews()
        val list = SiloVpn.profiles(this)
        if (list.isEmpty()) {
            serversBox.add(text(15f, muted = true).apply { text = "No servers yet." }, 6)
            return
        }
        list.forEach { prof ->
            val on = prof.id == SiloVpn.activeId && SiloVpn.phase != SiloVpn.Phase.OFF
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val main = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                tag = prof.id
                setPadding(dp(14), dp(12), dp(14), dp(12))
                val edge = if (on) p.primary.toArgb() else p.border.toArgb()
                background = rounded(p.surfaceElevated.toArgb(), edge, 14, if (on) 2 else 1)
                isClickable = true
                isFocusable = true
                setOnFocusChangeListener { v, focused ->
                    (v.background as? GradientDrawable)?.setStroke(dp(if (focused) 3 else if (on) 2 else 1), if (focused) p.text.toArgb() else edge)
                }
                setOnClickListener { if (on) disconnect() else connect(prof) }
                setOnLongClickListener { serverMenu(prof); true }
            }
            main.addView(text(16f, bold = true).apply {
                text = (if (on) "● " else "") + prof.name
                if (on) setTextColor(p.primary.toArgb())
            })
            main.addView(text(13f, muted = true).apply {
                text = typeLabel(prof.type) + when {
                    !on -> " · Select to connect"
                    SiloVpn.phase == SiloVpn.Phase.CONNECTED -> " · Connected · select to disconnect"
                    else -> " · Connecting…"
                }
            })
            rowView.addView(main, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val more = button("⋯") { serverMenu(prof) }.apply { tag = "${prof.id}:more" }
            rowView.addView(more, LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
            serversBox.add(rowView, 8)
            if (focusedTag == prof.id) main.requestFocus()
            if (focusedTag == "${prof.id}:more") more.requestFocus()
        }
    }

    @SuppressLint("SetTextI18n")
    private fun renderOpenVpnNote() {
        openVpnNote.removeAllViews()
        val needs = SiloVpn.profiles(this).any { it.type == SiloVpn.OPENVPN } && !OpenVpnRemote.isInstalled(this)
        openVpnNote.visibility = if (needs) View.VISIBLE else View.GONE
        if (!needs) return
        openVpnNote.add(text(16f, bold = true).apply { text = "OpenVPN needs one more app" }, 0)
        openVpnNote.add(text(14f, muted = true).apply {
            text = "Install the free OpenVPN for Android app (by Arne Schwabe). Silo+ uses it to run your OpenVPN servers; " +
                "you'll only see it to approve Silo+ the first time."
        }, 4)
        openVpnNote.add(button("Get OpenVPN for Android") { getOpenVpn() }, 12, fill = false)
    }

    // ---------- actions ----------

    private fun mainAction() {
        when (SiloVpn.phase) {
            SiloVpn.Phase.CONNECTED, SiloVpn.Phase.CONNECTING -> disconnect()
            SiloVpn.Phase.DISCONNECTING -> Unit
            SiloVpn.Phase.OFF -> SiloVpn.lastProfile(this)?.let { connect(it) } ?: pickFile()
        }
    }

    private fun connect(prof: SiloVpn.Profile) {
        pending = prof
        if (prof.type == SiloVpn.WIREGUARD) {
            val ask = SiloVpn.wireGuardPermission(this)
            if (ask != null) startForResult(ask, REQ_WIREGUARD) else go(prof)
            return
        }
        if (!OpenVpnRemote.isInstalled(this)) {
            renderOpenVpnNote()
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("OpenVPN for Android needed")
                .setMessage("${prof.name} is an OpenVPN server. Install the free OpenVPN for Android app, then connect again.")
                .setPositiveButton("Get it") { _, _ -> getOpenVpn() }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        scope.launch {
            try {
                val ask = SiloVpn.openVpnApiPermission(this@VpnActivity)
                if (ask != null) startForResult(ask, REQ_OPENVPN_API) else openVpnStep2(prof)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                showError(t)
            }
        }
    }

    private fun openVpnStep2(prof: SiloVpn.Profile) {
        scope.launch {
            try {
                val ask = SiloVpn.openVpnServicePermission(this@VpnActivity)
                if (ask != null) startForResult(ask, REQ_OPENVPN_SERVICE) else go(prof)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                showError(t)
            }
        }
    }

    private fun go(prof: SiloVpn.Profile) {
        scope.launch {
            try {
                SiloVpn.connect(this@VpnActivity, prof)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                showError(t)
            }
            render(force = true)
        }
    }

    private fun disconnect() {
        scope.launch {
            SiloVpn.disconnect(this@VpnActivity)
            render(force = true)
        }
    }

    private fun startForResult(intent: Intent, code: Int) {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, code)
        } catch (e: ActivityNotFoundException) {
            showError(IllegalStateException("This device can't show the VPN permission screen."))
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            if (resultCode == RESULT_OK && data != null) importPicked(data)
            return
        }
        val prof = pending ?: return
        if (resultCode != RESULT_OK) {
            toast(if (requestCode == REQ_OPENVPN_API) "Silo+ needs OpenVPN for Android's OK to connect." else "The VPN needs your OK to connect.")
            return
        }
        when (requestCode) {
            REQ_WIREGUARD, REQ_OPENVPN_SERVICE -> go(prof)
            REQ_OPENVPN_API -> openVpnStep2(prof)
        }
    }

    private fun serverMenu(prof: SiloVpn.Profile) {
        val on = prof.id == SiloVpn.activeId && SiloVpn.phase != SiloVpn.Phase.OFF
        val items = arrayOf(if (on) "Disconnect" else "Connect", "Rename", "Remove")
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(prof.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> if (on) disconnect() else connect(prof)
                    1 -> ask("Rename", "Name", prof.name, multiLine = false) { SiloVpn.rename(this, prof.id, it) }
                    2 -> AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Remove ${prof.name}?")
                        .setMessage("Its file is deleted from this device.")
                        .setPositiveButton("Remove") { _, _ ->
                            scope.launch {
                                if (on) SiloVpn.disconnect(this@VpnActivity)
                                SiloVpn.remove(this@VpnActivity, prof.id)
                                render(force = true)
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .show()
    }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_FILE)
        } catch (e: ActivityNotFoundException) {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("No file picker here")
                .setMessage(
                    "This device can't browse for files. Use Add from a link with your VPN shop's download link, " +
                        "or add your servers on your phone and send them with Set up from phone.",
                )
                .setPositiveButton("Add from a link") { _, _ -> askLink() }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun importPicked(data: Intent) {
        val uris = buildList<Uri> {
            data.clipData?.let { clip -> for (i in 0 until clip.itemCount) add(clip.getItemAt(i).uri) }
            if (isEmpty()) data.data?.let { add(it) }
        }
        scope.launch {
            val added = ArrayList<SiloVpn.Profile>()
            val skipped = ArrayList<String>()
            for (uri in uris) {
                try {
                    val (name, bytes) = withContext(Dispatchers.IO) { readUri(uri) }
                    val (a, s) = withContext(Dispatchers.IO) { SiloVpn.addAll(this@VpnActivity, name, bytes) }
                    added += a
                    skipped += s
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    skipped += t.message ?: "Couldn't read a file"
                }
            }
            reportAdded(added, skipped)
        }
    }

    private fun readUri(uri: Uri): Pair<String, ByteArray> {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Server"
        val bytes = contentResolver.openInputStream(uri)?.use { SiloVpn.readCapped(it) } ?: error("$name is too big for a server file.")
        return name to bytes
    }

    private fun askLink() {
        ask("Add from a link", "https://…/server.ovpn", "", multiLine = false, inputKind = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) { url ->
            scope.launch {
                toast("Downloading…")
                try {
                    val (name, bytes) = SiloVpn.download(url)
                    val (a, s) = withContext(Dispatchers.IO) { SiloVpn.addAll(this@VpnActivity, name, bytes) }
                    reportAdded(a, s)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    showError(IllegalStateException("Couldn't download that link: ${t.message ?: t.javaClass.simpleName}"))
                }
            }
        }
    }

    private fun askPaste() {
        ask("Paste a config", "Paste the whole .conf or .ovpn here", "", multiLine = true) { config ->
            ask("Name this server", "e.g. London", "", multiLine = false) { name ->
                try {
                    val added = SiloVpn.add(this, name.ifBlank { "Server" }, config)
                    reportAdded(listOf(added), emptyList())
                } catch (t: Throwable) {
                    showError(t)
                }
            }
        }
    }

    private fun reportAdded(added: List<SiloVpn.Profile>, skipped: List<String>) {
        render(force = true)
        if (skipped.isEmpty()) {
            toast(if (added.size == 1) "Added ${added[0].name}" else "Added ${added.size} servers")
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (added.isEmpty()) "Nothing added" else "Added ${added.size}, skipped ${skipped.size}")
            .setMessage(skipped.take(8).joinToString("\n") { "•  $it" })
            .setPositiveButton("OK", null)
            .show()
    }

    private fun ask(
        title: String,
        hint: String,
        initial: String,
        multiLine: Boolean,
        inputKind: Int = InputType.TYPE_CLASS_TEXT,
        onOk: (String) -> Unit,
    ) {
        val input = EditText(this).apply {
            this.hint = hint
            setText(initial)
            if (multiLine) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                minLines = 6
                maxLines = 12
                gravity = Gravity.TOP
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            } else {
                inputType = inputKind
                setSingleLine(true)
            }
        }
        val wrap = LinearLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(wrap)
            .setPositiveButton("OK") { _, _ -> onOk(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }

    private fun getOpenVpn() {
        val tries = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${OpenVpnRemote.PACKAGE}")),
            Intent(Intent.ACTION_VIEW, Uri.parse("amzn://apps/android?p=${OpenVpnRemote.PACKAGE}")),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/${OpenVpnRemote.PACKAGE}/")),
        )
        for (i in tries) {
            try {
                startActivity(i)
                return
            } catch (e: ActivityNotFoundException) {
            }
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Get OpenVPN for Android")
            .setMessage("No app store here. Download it from f-droid.org/packages/${OpenVpnRemote.PACKAGE} (for example with the Downloader app on Fire TV), install it, then come back.")
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showError(t: Throwable) {
        if (isFinishing) return
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("VPN")
            .setMessage(t.message ?: "Something went wrong.")
            .setPositiveButton("OK", null)
            .show()
        render(force = true)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_WIREGUARD = 7101
        private const val REQ_OPENVPN_API = 7102
        private const val REQ_OPENVPN_SERVICE = 7103
        private const val REQ_FILE = 7104

        fun start(context: Context) = context.startActivity(Intent(context, VpnActivity::class.java).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}
