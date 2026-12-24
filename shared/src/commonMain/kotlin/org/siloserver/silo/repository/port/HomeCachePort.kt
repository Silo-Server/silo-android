package org.siloserver.silo.repository.port

import org.siloserver.silo.model.section.ResolvedSection

/** A cached home layout plus when the server read it came from started. */
data class HomeCacheSnapshot(
    val sections: List<ResolvedSection>,
    val cachedAtMs: Long,
)

data class HomeCacheWriteLease(val identityGeneration: Long)

/**
 * Offline read cache for the home screen (Track B). [HomeViewModel] serves the
 * cached layout instantly (stale-while-revalidate) so the app opens to content
 * with no network, then refreshes and re-caches on a successful fetch.
 *
 * Lives in commonMain so the shared ViewModel can depend on it; the Room-backed
 * implementation is Android-only and bound in the platform DI module. The
 * default no-op keeps commonMain/tests network-only.
 *
 * Cache is keyed by the active `(serverId, profileId)` inside the impl, and only
 * written for a *fully resolved* fetch — a partial refresh must not overwrite a
 * good cached home.
 */
interface HomeCachePort {
    /**
     * The artwork cache fingerprint Home is read at now. Capture it before the
     * Home read and pass it to the write, so the sections are cached under the
     * layout they were sized for.
     */
    suspend fun artworkFingerprint(): String? = null

    /** Startup may fill an empty scoped cache, never replace a screen result. */
    suspend fun cacheHomeV2IfAbsent(sections: List<ResolvedSection>, owner: org.siloserver.silo.network.AuthScopeSnapshot,
        artworkFingerprint: String? = null, readAtMs: Long, stillCurrent: () -> Boolean = { true }) {}

    /** [readAtMs] is when the server read behind [sections] started; an edit of a saved Home keeps its time. */
    suspend fun cacheHomeV2(sections: List<ResolvedSection>, owner: org.siloserver.silo.network.AuthScopeSnapshot,
        artworkFingerprint: String? = null, readAtMs: Long, stillCurrent: () -> Boolean = { true }) {}
    suspend fun getCachedHomeV2(owner: org.siloserver.silo.network.AuthScopeSnapshot): HomeCacheSnapshot? = null

    /** Forgets every saved Home of this owner's profile: any artwork width, any earlier identity generation. */
    suspend fun clearHomeV2(owner: org.siloserver.silo.network.AuthScopeSnapshot) {}

    suspend fun cacheHome(sections: List<ResolvedSection>) {}
    suspend fun cacheHome(sections: List<ResolvedSection>, lease: HomeCacheWriteLease) {
        cacheHome(sections)
    }
    suspend fun getCachedHome(): HomeCacheSnapshot? = null
}

/** Network-only default: caches nothing, returns nothing. */
object NoOpHomeCachePort : HomeCachePort
