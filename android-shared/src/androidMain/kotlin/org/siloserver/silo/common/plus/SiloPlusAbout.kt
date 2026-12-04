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
                "A huge thank you to the Silo development team for their work on this project.\n\n" +
                    "I personally wanted a few extra bits included, so I decided to make Silo+. " +
                    "It's Silo, with a few extras included (Live TV, Games and more).\n\n" +
                    "Silo+ is made by Pedrod86.\n\n" +
                    "Silo is free software under the GNU AGPL-3.0, and so is Silo+. Source code:\n" +
                    "github.com/Pedrod86/silo-android (silo-plus branch)\n" +
                    "Silo: github.com/Silo-Server",
            )
            .setPositiveButton("Close", null)
            .show()
    }
}
