package org.siloserver.silo.common.plus

import android.app.AlertDialog
import android.content.Context

/** "About Silo+": who made it, and thanks to the people who made Silo. */
object SiloPlusAbout {
    fun show(context: Context) {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("About Silo+ $version")
            .setMessage(
                "Silo+ is a personal build of Silo, created by Pedrod86.\n\n" +
                    "A huge thank you to the Silo developers for their top-class workmanship in creating Silo. " +
                    "Everything great about this app is their work; Silo+ just makes it personal with a few extras " +
                    "(Live TV, Games, themes and more).\n\n" +
                    "Silo is free software under the GNU AGPL-3.0, and so is Silo+. Source code:\n" +
                    "github.com/Pedrod86/silo-android (silo-plus branch)\n" +
                    "Silo: github.com/Silo-Server",
            )
            .setPositiveButton("Close", null)
            .show()
    }
}
