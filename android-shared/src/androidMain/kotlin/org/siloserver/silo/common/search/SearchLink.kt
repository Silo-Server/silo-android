package org.siloserver.silo.common.search

import android.app.SearchManager
import android.content.Intent
import android.net.Uri

/**
 * `silo://search?q=<term>` opens Search with the term filled in, as on Apple
 * (`SiriSearchLink`). A search the system or an assistant sends becomes this
 * link too, so it waits for sign-in and profile choice like every other link.
 */
object SearchLink {
    private const val HOST = "search"
    private const val TERM = "q"

    /** Longest term taken from another app, as long as the TV search field allows. */
    const val MAX_TERM_LENGTH = 200

    /** Google's "search <term> on <app>", from Assistant and Gemini. */
    private const val ACTION_GOOGLE_SEARCH = "com.google.android.gms.actions.SEARCH_ACTION"

    /**
     * The link for a search [intent], or null when it is some other intent.
     * Reopening Silo from the recent apps repeats the intent that first opened
     * it, which is nobody's search anymore.
     */
    fun fromIntent(intent: Intent): Uri? = when {
        intent.action != Intent.ACTION_SEARCH && intent.action != ACTION_GOOGLE_SEARCH -> null
        intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 -> null
        else -> Uri.Builder()
            .scheme("silo")
            .authority(HOST)
            .appendQueryParameter(TERM, intent.getStringExtra(SearchManager.QUERY).orEmpty().take(MAX_TERM_LENGTH))
            .build()
    }

    /** The trimmed term, empty when the link has none; null when [uri] is not a search link. */
    fun term(uri: Uri): String? =
        if (uri.scheme == "silo" && uri.host.equals(HOST, ignoreCase = true)) {
            uri.getQueryParameter(TERM).orEmpty().trim().take(MAX_TERM_LENGTH)
        } else {
            null
        }
}
