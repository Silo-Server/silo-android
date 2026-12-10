package org.siloserver.silo.common.emby

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import org.siloserver.silo.common.plus.SiloPlusThemes

/**
 * Silo+ "Media Servers": Emby, Jellyfin and Plex in one place, each with
 * whether you're signed in. Picking one opens it, or its sign-in (server
 * address, username and password; Plex also takes a link code).
 */
class MediaServersActivity : Activity() {

    private val p get() = SiloPlusThemes.p
    private val isTv by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
    private lateinit var list: LinearLayout

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        val root = FrameLayout(this).apply { setBackgroundColor(p.background.toArgb()) }
        val inset = if (isTv) SiloPlusThemes.insetFraction else 0f
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padX = dp(if (isTv) 48 else 20) + (resources.displayMetrics.widthPixels * inset).toInt()
            val padY = dp(if (isTv) 32 else 24) + (resources.displayMetrics.heightPixels * inset).toInt()
            setPadding(padX, padY, padX, padY)
        }
        col.addView(text(if (isTv) 28f else 24f, bold = true).apply { text = "Media Servers" })
        col.addView(text(14f, muted = true).apply {
            text = "Your Silo servers, Emby, Jellyfin and Plex, and network shares, all in Silo+. Add as many Silo servers as you like and switch between them here."
            setPadding(0, dp(6), 0, dp(16))
        })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(list)
        root.addView(ScrollView(this).apply { addView(col) })
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val focusKind = (currentFocus?.tag as? String) ?: intent.getStringExtra(EXTRA_KIND)
        list.removeAllViews()
        var toFocus: View? = null
        // Silo+ "Silo servers": every saved Silo server, switched to in one tap.
        list.addView(sectionLabel("Silo servers"))
        org.siloserver.silo.common.plus.SiloPlusSiloServers.rows().forEach { silo ->
            val tagId = "silo-${silo.server.id}"
            val row = serverRow(
                tag = tagId,
                badge = MediaServerBadge.view(this, MediaServerBadge.SILO, dp(if (isTv) 44 else 40)),
                title = silo.name,
                subtitle = silo.status,
                action = when {
                    silo.isActive && silo.account != null && !silo.account.needsSignIn -> "Open  ›"
                    silo.account == null || silo.account.needsSignIn -> "Sign in  ›"
                    else -> "Switch  ›"
                },
            ) { org.siloserver.silo.common.plus.SiloPlusSiloServers.open(this, silo) }
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
            if (tagId == focusKind) toFocus = row
        }
        val addSilo = serverRow(
            tag = "silo-add",
            badge = text(26f, bold = true).apply {
                text = "+"
                gravity = Gravity.CENTER
                setTextColor(p.primary.toArgb())
            },
            title = "Add a Silo server",
            subtitle = "Keep several Silo servers in Silo+ and switch between them here",
            action = "Add  ›",
        ) { org.siloserver.silo.common.plus.SiloPlusSiloServers.add(this) }
        list.addView(addSilo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(18) })
        if (focusKind == "silo-add") toFocus = addSilo

        list.addView(sectionLabel("Emby, Jellyfin and Plex"))
        EmbyClient.KINDS.forEach { kind ->
            val acc = EmbyClient.account(this, kind)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                tag = kind
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = rowBackground()
                setOnClickListener { open(this@MediaServersActivity, kind) }
            }
            val size = dp(if (isTv) 44 else 40)
            row.addView(MediaServerBadge.view(this, kind, size), LinearLayout.LayoutParams(size, size))
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, dp(8), 0)
            }
            texts.addView(text(18f, bold = true).apply { text = EmbyClient.label(kind) })
            texts.addView(text(14f, muted = true).apply { text = status(this@MediaServersActivity, kind) })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(text(15f, bold = true).apply {
                text = if (acc == null) "Sign in  ›" else "Open  ›"
                setTextColor(p.primary.toArgb())
            })
            if (acc != null) {
                row.setOnLongClickListener {
                    manage(this@MediaServersActivity, kind) { render() }
                    true
                }
            }
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
            if (acc != null) {
                val signOut = text(14f, bold = true).apply {
                    text = "Sign out of ${EmbyClient.label(kind)}"
                    isFocusable = true
                    isClickable = true
                    tag = "out-$kind"
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    background = rowBackground()
                    setOnClickListener { confirmSignOut(this@MediaServersActivity, kind) { render() } }
                }
                list.addView(signOut, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(16)
                    leftMargin = dp(8)
                })
            }
            if (kind == focusKind) toFocus = row
        }
        // Silo+ network shares: films and shows straight off a NAS or computer.
        val shares = org.siloserver.silo.common.games.RemoteLocations.all(this).size
        val sharesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            tag = "shares"
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rowBackground()
            setOnClickListener { org.siloserver.silo.common.plus.shares.SharesActivity.start(this@MediaServersActivity) }
        }
        val size = dp(if (isTv) 44 else 40)
        sharesRow.addView(text(26f).apply {
            text = "🗄"
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(size, size))
        val sharesTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(8), 0)
        }
        sharesTexts.addView(text(18f, bold = true).apply { text = "Network shares" })
        sharesTexts.addView(text(14f, muted = true).apply {
            text = if (shares == 0) "Play videos from a NAS or computer (SMB, FTP, SFTP, WebDAV)" else "$shares saved · SMB, FTP, SFTP, WebDAV"
        })
        sharesRow.addView(sharesTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sharesRow.addView(text(15f, bold = true).apply {
            text = "Open  ›"
            setTextColor(p.primary.toArgb())
        })
        list.addView(sharesRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        if (focusKind == "shares") toFocus = sharesRow

        (toFocus ?: (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.isFocusable })?.requestFocus()
    }

    private fun sectionLabel(label: String) = text(13f, bold = true, muted = true).apply {
        text = label.uppercase()
        letterSpacing = 0.08f
        setPadding(dp(4), dp(4), 0, dp(8))
    }

    /** A focusable hub row: badge, title and status, and its action on the right. */
    private fun serverRow(tag: String, badge: View, title: String, subtitle: String, action: String, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            this.tag = tag
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rowBackground()
            setOnClickListener { onClick() }
        }
        val size = dp(if (isTv) 44 else 40)
        row.addView(badge, LinearLayout.LayoutParams(size, size))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(8), 0)
        }
        texts.addView(text(18f, bold = true).apply { text = title })
        texts.addView(text(14f, muted = true).apply { text = subtitle })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text(15f, bold = true).apply {
            text = action
            setTextColor(p.primary.toArgb())
        })
        return row
    }

    private fun rowBackground() = StateListDrawable().apply {
        val r = dp(14).toFloat()
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            cornerRadius = r
            setColor(p.surface.toArgb())
            setStroke(dp(2), p.primary.toArgb())
        })
        addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
            cornerRadius = r
            setColor(p.primary.copy(alpha = 0.25f).toArgb())
        })
        addState(intArrayOf(), GradientDrawable().apply {
            cornerRadius = r
            setColor(p.surface.toArgb())
        })
    }

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(this@MediaServersActivity, bold = bold) ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    companion object {
        private const val EXTRA_KIND = "kind"

        fun start(context: Context, kind: String? = null) {
            context.startActivity(Intent(context, MediaServersActivity::class.java).apply {
                if (kind != null) putExtra(EXTRA_KIND, kind)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        /** "Signed in as alex on Living room" or "Not signed in". */
        fun status(context: Context, kind: String): String {
            val acc = EmbyClient.account(context, kind) ?: return "Not signed in"
            val server = acc.serverName.ifBlank { runCatching { android.net.Uri.parse(acc.api).host }.getOrNull().orEmpty() }
            return if (server.isBlank()) "Signed in as ${acc.userName}" else "Signed in as ${acc.userName} on $server"
        }

        /** Opens the server, or its sign-in (address, username and password) when signed out. */
        fun open(context: Context, kind: String) = EmbyActivity.start(context, kind)

        /** For settings: a signed-out server goes to its sign-in; a signed-in one offers Open or Sign out. */
        fun manage(activity: Activity, kind: String, onChanged: () -> Unit = {}) {
            if (EmbyClient.account(activity, kind) == null) {
                open(activity, kind)
                return
            }
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(EmbyClient.label(kind))
                .setMessage(status(activity, kind))
                .setPositiveButton("Open") { _, _ -> open(activity, kind) }
                .setNegativeButton("Sign out") { _, _ -> confirmSignOut(activity, kind, onChanged) }
                .setNeutralButton("Close", null)
                .show()
        }

        @SuppressLint("SetTextI18n")
        private fun confirmSignOut(activity: Activity, kind: String, onChanged: () -> Unit) {
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Sign out of ${EmbyClient.label(kind)}?")
                .setMessage("Its films and shows leave your search until you sign in again.")
                .setPositiveButton("Sign out") { _, _ ->
                    EmbyClient.signOut(activity, kind)
                    onChanged()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }
}
