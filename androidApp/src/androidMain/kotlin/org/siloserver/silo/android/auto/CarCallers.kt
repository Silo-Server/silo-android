@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.android.auto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.media3.session.MediaSession
import java.security.MessageDigest

/**
 * Who may browse the library: it is one profile's, and any app can bind to the
 * playback service. Controlling what is already playing is Media3's to allow.
 */
class CarCallers(private val context: Context) {
    fun mayBrowse(caller: MediaSession.ControllerInfo): Boolean = mayBrowse(caller.packageName, caller.uid)

    /**
     * [uid] comes from the system and [packageName] from the caller, so the name
     * counts only once the system confirms that the uid owns it.
     */
    fun mayBrowse(packageName: String?, uid: Int): Boolean {
        if (isSilo(uid) || uid == Process.SYSTEM_UID) return true
        val keys = KNOWN[packageName ?: return false] ?: return false
        return context.packageManager.getPackagesForUid(uid)?.contains(packageName) == true &&
            signers(packageName).any(keys::contains)
    }

    /** Whether this is Silo's own controller: its screens and its audiobook session. */
    fun isSilo(uid: Int): Boolean = uid == Process.myUid()

    private fun signers(packageName: String): Set<String> = try {
        val manager = context.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.run {
                if (hasMultipleSigners()) apkContentsSigners else signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
        }
        signatures.orEmpty().mapTo(mutableSetOf()) { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    } catch (_: PackageManager.NameNotFoundException) {
        emptySet()
    }

    private companion object {
        /** Google's published release keys (android/uamp `allowed_media_browser_callers.xml`). */
        val KNOWN = mapOf(
            // Android Auto: its release key and the one it was rotated to.
            "com.google.android.projection.gearhead" to setOf(
                "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf",
                "1ca8dcc0bed3cbd872d2cb791200c0292ca9975768a82d676b8b424fb65b5295",
            ),
            // Google Assistant.
            "com.google.android.googlequicksearchbox" to setOf(
                "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83",
            ),
        )
    }
}
