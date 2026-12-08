package org.siloserver.silo.common.games

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.util.TypedValue
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Adding and editing a network location (SMB, FTP, SFTP, WebDAV). One list
 * of locations serves Silo+ Games and Silo+ network shares, so a NAS added
 * once shows in both.
 */
object RemoteLocationForm {

    enum class Purpose { GAMES, VIDEOS }

    fun chooseType(activity: Activity, purpose: Purpose, onSaved: (RemoteLocation) -> Unit) {
        val types = listOf("smb" to "Windows / NAS share (SMB)", "ftp" to "FTP", "sftp" to "SFTP (SSH)", "webdav" to "WebDAV / Nextcloud / ownCloud")
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Add a network location")
            .setItems(types.map { it.second }.toTypedArray()) { _, which ->
                val t = types[which].first
                edit(activity, RemoteLocation("", t, "", "", RemoteLocation.defaultPort(t), "", "", ""), purpose, onSaved, onRemoved = {})
            }
            .show()
    }

    fun edit(activity: Activity, loc: RemoteLocation, purpose: Purpose, onSaved: (RemoteLocation) -> Unit, onRemoved: () -> Unit) {
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()
        val games = purpose == Purpose.GAMES
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), 0)
        }
        fun field(label: String, value: String, hint: String, kind: Int = InputType.TYPE_CLASS_TEXT): EditText {
            form.addView(TextView(activity).apply { text = label; setPadding(0, dp(8), 0, 0) })
            val e = EditText(activity).apply {
                setText(value)
                this.hint = hint
                inputType = kind
                setSingleLine(true)
            }
            form.addView(e)
            return e
        }
        val name = field("Name", loc.name, if (games) "My games" else "Living room NAS")
        val host = field(
            if (loc.type == "webdav") "Address" else "Server",
            loc.host,
            when (loc.type) {
                "webdav" -> "https://cloud.example.com/remote.php/dav/files/me"
                else -> "192.168.1.20 or nas.local"
            },
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        val port = if (loc.type != "webdav") field("Port", loc.port.toString(), RemoteLocation.defaultPort(loc.type).toString(), InputType.TYPE_CLASS_NUMBER) else null
        val path = field(
            if (loc.type == "smb") "Share and folder" else "Folder (optional)",
            loc.path,
            when {
                loc.type == "smb" && games -> "Games/ROMs (the first part is the share)"
                loc.type == "smb" -> "Media or Media/Films (the first part is the share)"
                games -> "/games"
                else -> "/media"
            },
        )
        val user = field("Username", loc.user, if (loc.type == "smb") "Leave empty for guest" else "username")
        val pass = field("Password", loc.password, "password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val domain = if (loc.type == "smb") field("Domain / workgroup (optional)", loc.domain, "WORKGROUP") else null
        val b = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(loc.typeLabel)
            .setView(ScrollView(activity).apply { addView(form) })
            .setPositiveButton("Save and browse") { _, _ ->
                val h = host.text.toString().trim()
                if (h.isEmpty()) {
                    Toast.makeText(activity, "Add the server address", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val saved = loc.copy(
                    id = loc.id.ifBlank { java.lang.Long.toString(System.currentTimeMillis(), 36) },
                    name = name.text.toString().trim().ifBlank { h.removePrefix("https://").removePrefix("http://").substringBefore('/') },
                    host = h,
                    port = port?.text?.toString()?.toIntOrNull() ?: RemoteLocation.defaultPort(loc.type),
                    path = path.text.toString().trim(),
                    user = user.text.toString().trim(),
                    password = pass.text.toString(),
                    domain = domain?.text?.toString()?.trim().orEmpty(),
                )
                RemoteLocations.save(activity, saved)
                onSaved(saved)
            }
            .setNegativeButton("Cancel", null)
        if (loc.id.isNotBlank()) {
            b.setNeutralButton("Remove") { _, _ ->
                RemoteLocations.delete(activity, loc.id)
                onRemoved()
            }
        }
        b.show()
    }
}
