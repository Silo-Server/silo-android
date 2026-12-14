package org.siloserver.silo.android.sync

import android.content.Intent

// Custom hosts cannot be added to a signed manifest at runtime. Accept the browser's
// explicit Share action and explicit VIEW intents, then use the usual page review.
internal fun Intent.takeSyncPageLink(page: String): String? {
    val link = when (action) {
        Intent.ACTION_SEND -> {
            if (type != "text/plain") return null
            val text = getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            removeExtra(Intent.EXTRA_TEXT)
            clipData = null
            text?.trim()
        }
        Intent.ACTION_VIEW -> dataString
        else -> null
    } ?: return null
    return link.takeIf { it.length <= 8192 && it.startsWith("$page/allow#v1.") }
}
