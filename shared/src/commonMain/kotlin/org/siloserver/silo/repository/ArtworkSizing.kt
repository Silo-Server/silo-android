package org.siloserver.silo.repository

import org.siloserver.silo.network.ArtworkWidths

/** The reads whose artwork the apps size per slot. */
enum class ArtworkSurface {
    /** Home sections and layout, and a library's section rows. */
    HOME,

    /** For You (`/recommendations/discover`). */
    DISCOVER,

    /** Item detail: the hero backdrop, title logo and cast photos. */
    DETAIL,

    /** Item detail for a Watch Party's room, whose backdrop fills the screen on TV. */
    WATCH_PARTY,

    /** Home's rows in the Watch Party picker, whose chosen title's backdrop fills the screen on TV. */
    WATCH_PARTY_HOME,

    /** A season's episodes on its series' page. */
    EPISODES,

    /** A season's episodes on a season's or an episode's own page. */
    SEASON_EPISODES,

    /** The detail page's similar rail. */
    SIMILAR,

    /** Catalog grids: library browse, favorites, watchlist, filmography and collections. */
    BROWSE,
}

/** How wide each app draws each surface's artwork, in device pixels. */
fun interface ArtworkLayout {
    /** [surface]'s widths with cards scaled by [cardScale], the card-size preference's poster scale. */
    fun widths(surface: ArtworkSurface, cardScale: Float): ArtworkWidths

    /**
     * The active card-size preference's poster scale. It may load the saved
     * preference first, so the first reads after launch use it.
     */
    suspend fun cardScale(): Float = 1f
}

/**
 * Per-slot artwork widths for each read, sent only to a server that
 * advertises them; requests to an older server stay as they were.
 */
class ArtworkSizing(
    private val layout: ArtworkLayout?,
    private val capabilities: ImageCapabilitiesSession?,
) {
    /**
     * The widths to send with [surface]'s read, or null to send none. They are
     * bound to the server that advertised them.
     */
    suspend fun request(surface: ArtworkSurface): ArtworkWidths? = sizedRead(surface).widths

    /**
     * [request]'s widths, and whether the answer may be cached under this
     * layout's fingerprint. Not when it goes without widths only because the
     * capability check didn't answer in time: the server may size artwork per
     * screen, and this answer isn't sized for any. Both are decided before the
     * read goes out, so the check answering mid-read can't change them.
     */
    suspend fun sizedRead(surface: ArtworkSurface): SizedRead {
        val layout = layout ?: return SizedRead(null, cacheable = true)
        val capabilities = capabilities ?: return SizedRead(null, cacheable = true)
        val probe = capabilities.settled() ?: return SizedRead(null, cacheable = false)
        val slots = probe.capabilities?.acceptedWidthSlots.orEmpty()
        val widths = layout.widths(surface, layout.cardScale()).only(slots).takeUnless { it.isEmpty }
        return SizedRead(widths?.copy(serverId = probe.serverId), cacheable = true)
    }

    /** A read's widths, or null to send none, and whether its answer may be cached. */
    data class SizedRead(val widths: ArtworkWidths?, val cacheable: Boolean)

    /**
     * The cache fingerprint of [surface] on this device: the widths it is
     * drawn at, whether or not the server takes them, so it doesn't depend on
     * the capability probe (which can't answer offline). Changing the card
     * size or folding gives a new fingerprint. Capture it with the read's
     * widths and cache the result under it, so a fold during the read can't
     * file one layout's artwork under another's key.
     */
    suspend fun cacheFingerprint(surface: ArtworkSurface): String =
        layout?.let { it.widths(surface, it.cardScale()).key }.orEmpty()

    /** [prefix] bound to [surface]'s current cache fingerprint. */
    suspend fun cacheKey(prefix: String, surface: ArtworkSurface): String = cacheKey(prefix, cacheFingerprint(surface))

    companion object {
        /** Sends no widths; for tests and callers outside the apps. */
        val None = ArtworkSizing(null, null)

        /** [prefix] bound to a captured cache [fingerprint]. */
        fun cacheKey(prefix: String, fingerprint: String): String =
            if (fingerprint.isEmpty()) prefix else "$prefix@$fingerprint"
    }
}
