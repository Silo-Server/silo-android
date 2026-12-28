package org.siloserver.silo.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.model.section.RecipeDefinition
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.repository.port.HomeCachePort
import org.siloserver.silo.repository.port.NoOpHomeCachePort
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.SectionOverride
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.ProfileSectionsV2Api
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.network.map
import org.siloserver.silo.util.wallClockMillis

/**
 * A confirmed change also applies to the last good Home while a refresh is unavailable.
 * The rows in [gone] left the page with it.
 * After a reset ([isReset]) only the server knows the rows, so Home has to be read again.
 */
internal class ConfirmedHomeLayout(
    val owner: AuthScopeSnapshot,
    rows: List<ProfileSectionSetting>,
    private val gone: Set<String> = emptySet(),
    val isReset: Boolean = false,
) {
    private val hidden = rows.filter { it.hidden }.mapTo(mutableSetOf()) { it.id }
    private val rank = rows.mapIndexed { index, row -> row.id to index }.toMap()
    val hasHiddenRows get() = hidden.isNotEmpty()

    fun arrange(sections: List<ResolvedSection>): List<ResolvedSection> {
        val visible = sections.filterNot { it.id in hidden || it.id in gone }
        val sorted = visible.filter { it.id in rank }.sortedBy { rank[it.id] }.iterator()
        // Keep server-injected rows that have no corresponding setting in place.
        return visible.map { if (it.id in rank) sorted.next() else it }
    }
}

class HomeLayoutChanges(private val cache: HomeCachePort = NoOpHomeCachePort) {
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()
    internal var latest: ConfirmedHomeLayout? = null
        private set
    internal val cacheLock = Mutex()

    internal suspend fun confirmed(owner: AuthScopeSnapshot, rows: List<ProfileSectionSetting>, gone: Set<String> = emptySet()) {
        val change = ConfirmedHomeLayout(owner, rows, gone)
        cacheLock.withLock {
            latest = change
            _revision.update { it + 1 }
            // Also update the cache if Settings is the only screen alive.
            val artwork = cache.artworkFingerprint()
            val cached = cache.getCachedHomeV2(owner)
            // The copy for another fold or card size would show a deleted row again.
            if (gone.isNotEmpty()) cache.clearHomeV2(owner)
            if (cached == null) return
            val arranged = change.arrange(cached.sections)
            if ((gone.isNotEmpty() || arranged != cached.sections) && artwork == cache.artworkFingerprint()) {
                cache.cacheHomeV2(arranged, owner, artwork, cached.cachedAtMs)
            }
        }
    }

    /** The profile's choices are deleted. Rows shown or cached before may be among them, so none are kept. */
    internal suspend fun reset(owner: AuthScopeSnapshot) {
        cacheLock.withLock {
            latest = ConfirmedHomeLayout(owner, rows = emptyList(), isReset = true)
            _revision.update { it + 1 }
            cache.clearHomeV2(owner)
            // Startup fills an absent Home, maybe from a read that began before the reset.
            cache.cacheHomeV2(emptyList(), owner, readAtMs = wallClockMillis())
        }
    }

    fun changed() {
        latest = null
        _revision.update { it + 1 }
    }
}

/** One page of settings, pinned to the profile and library that supplied it. */
data class ProfileHomeLayout(
    val owner: AuthScopeSnapshot,
    val rows: List<ProfileSectionSetting>,
    val scopedReplace: Boolean,
    val libraryId: Int? = null,
)

/** Only a failure after starting the replacement can conceal a committed edit. */
internal data class HomeLayoutSave(
    val result: ApiResult<List<ProfileSectionSetting>>,
    val putAttempted: Boolean,
)

/**
 * How a pin or unpin ended. [shown] is what the page has now, or null when a
 * lost answer leaves that unknown. [failure] is set when it isn't what was asked for.
 */
data class CollectionPinSave(val shown: Boolean?, val failure: ApiResult<*>? = null)

/** Saves the acting profile's row order and visibility for Home or one library. */
class ProfileHomeLayoutRepository(
    private val api: ProfileSectionsV2Api,
    private val changes: HomeLayoutChanges,
    internal val newId: () -> String = ::newOverrideId,
    private val legacy: LegacyHomeLayoutStore? = null,
    private val sections: SectionRepository? = null,
) {
    /**
     * Held by the same page’s saves and reads across editors. The repository outlives each
     * editor, so an editor reopened while an earlier one still saves reads
     * the layout after that save, not before it.
     */
    private val editorLock = Mutex()
    private val libraryLocks = mutableMapOf<Int, Mutex>()
    private val locksGuard = Mutex()

    internal suspend fun pageLock(libraryId: Int?): Mutex = if (libraryId == null) editorLock
        else locksGuard.withLock { libraryLocks.getOrPut(libraryId) { Mutex() } }

    internal fun nextUpChanged() = changes.changed()

    /** Home shows rows the saved layout no longer has that way. */
    internal fun homeOutdated() = changes.changed()

    suspend fun hasHiddenRows(owner: AuthScopeSnapshot): Boolean =
        api.settings(owner).getOrNull()?.any { it.hidden } == true

    internal suspend fun pendingLayout(owner: AuthScopeSnapshot): LegacyHomeLayout? {
        if (owner.credentialGenerationId != null || owner.profileId.isNullOrBlank()) return null
        return legacy?.let { editorLock.withLock { it.read(owner) } }
    }

    suspend fun migrate(owner: AuthScopeSnapshot) {
        if (legacy != null) editorLock.withLock { migrateLocked(owner) }
    }

    private suspend fun migrateLocked(owner: AuthScopeSnapshot) {
        if (owner.credentialGenerationId != null || owner.profileId.isNullOrBlank()) return
        val store = legacy ?: return
        val local = store.read(owner) ?: return
        val layout = read(owner).getOrNull() ?: return
        val edit = local.edit(layout.rows)
        if (edit.targetIds.isEmpty() || layout.rows.any { it.customized || it.isCustom || it.hidden }) {
            changes.confirmed(owner, layout.rows)
            store.retire(owner)
            return
        }
        // The final override read inside save also sees removed and unlisted rows.
        // A failed read or uncertain write leaves the old choices for a later check.
        val result = save(layout, edit, importing = true).result
        if (result is ApiResult.Success || (result is ApiResult.Error && result.error == "already_configured")) {
            store.retire(owner)
        }
    }

    internal suspend fun capture() = api.capture()

    /** The acting profile, for reads and saves that must stay with it. */
    suspend fun captureProfile(): AuthScopeSnapshot? = api.capture()

    internal suspend fun load(owner: AuthScopeSnapshot, libraryId: Int?): ApiResult<ProfileHomeLayout> {
        if (libraryId == null) migrateLocked(owner)
        return read(owner, libraryId)
    }

    internal suspend fun recipes(): ApiResult<List<RecipeDefinition>> =
        capture()?.let { api.recipes(it) } ?: ApiResult.Error(0, "identity_changed", "")

    internal suspend fun libraryPreviews(libraryId: Int, owner: AuthScopeSnapshot) =
        sections?.libraryPreviews(libraryId, owner)

    private suspend fun read(owner: AuthScopeSnapshot, libraryId: Int? = null): ApiResult<ProfileHomeLayout> {
        // Probe once per editor load. A failed probe must not silently turn
        // a scoped save into a replacement of the entire page.
        val scoped = when (val flags = api.supportsScopedReplace(owner)) {
            is ApiResult.Success -> flags.data
            is ApiResult.Error -> return flags
            is ApiResult.NetworkError -> return flags
        }
        return when (val rows = api.settings(owner, libraryId)) {
            is ApiResult.Success -> ApiResult.Success(ProfileHomeLayout(owner, rows.data, scoped, libraryId))
            is ApiResult.Error -> rows
            is ApiResult.NetworkError -> rows
        }
    }

    /** Rebase the user's choices under the page lock. Another device may have saved since load(). */
    internal suspend fun save(
        layout: ProfileHomeLayout,
        edit: HomeSectionEdit,
        importing: Boolean = false,
    ): HomeLayoutSave {
        val owner = layout.owner
        val libraryId = layout.libraryId
        val current = when (val read = api.settings(owner, libraryId)) {
            is ApiResult.Success -> read.data
            is ApiResult.Error -> return HomeLayoutSave(read, putAttempted = false)
            is ApiResult.NetworkError -> return HomeLayoutSave(read, putAttempted = false)
        }
        val saved = when (val read = api.overrides(owner, libraryId)) {
            is ApiResult.Success -> read.data
            is ApiResult.Error -> return HomeLayoutSave(read, putAttempted = false)
            is ApiResult.NetworkError -> return HomeLayoutSave(read, putAttempted = false)
        }
        if (importing && (saved.isNotEmpty() || current.any { it.customized || it.isCustom || it.hidden })) {
            return HomeLayoutSave(ApiResult.Error(0, "already_configured", ""), putAttempted = false)
        }
        val rows = edit.applyTo(current, layout.rows) ?: return HomeLayoutSave(layoutChanged(), putAttempted = false)
        val before = layout.rows + edit.removed
        if (edit.targetsOn(current).isEmpty()) {
            confirmed(owner, libraryId, rows, before)
            return HomeLayoutSave(ApiResult.Success(rows), putAttempted = false)
        }
        if (!agree(current, saved)) return HomeLayoutSave(layoutChanged(), putAttempted = false)
        val byRow = saved.associateBy { it.rowKey() }
        // The server shows the first hero the profile chose, so a new one also has to unset the others.
        val previousHeroes = if (edit.hero == null) emptySet()
            else rows.filter { it.id != edit.hero && byRow[it.rowKey()]?.featured == true }.ids()
        val targets = edit.targetsOn(current) + previousHeroes
        val overrides = buildHomeSectionOverrides(
            rows, saved, targets, edit.order != null, newId, layout.scopedReplace, newHero = edit.hero != null,
        )
        val listedIds = if (layout.scopedReplace) targets.toList() else null
        val result = api.replace(owner, overrides, listedIds, libraryId).map {
            // The server appends replaced custom rows after untouched ones.
            // Equal positions can therefore change order even on a hide.
            val tied = edit.order == null && rows.indices.any { i ->
                val row = rows[i]
                row.isCustom && row.id in targets &&
                    (rows.getOrNull(i - 1)?.position == row.position || rows.getOrNull(i + 1)?.position == row.position)
            }
            val savedRows = if (tied) api.settings(owner, libraryId).getOrNull() ?: rows else rows
            confirmed(owner, libraryId, savedRows, before)
            savedRows
        }
        return HomeLayoutSave(result, putAttempted = true)
    }

    /**
     * The two reads aren't atomic. Never resurrect a removed row or
     * confirm a layout whose positions or visibility disagree with the overrides.
     */
    private fun agree(rows: List<ProfileSectionSetting>, saved: List<SectionOverride>): Boolean {
        val byRow = saved.associateBy { it.rowKey() }
        return rows.none { row ->
            val override = byRow[row.rowKey()]
            override?.removed == true || (override?.hidden ?: false) != row.hidden ||
                (override?.position != null && override.position != row.position) ||
                (row.isCustom && override == null)
        }
    }

    private fun layoutChanged() = ApiResult.Error(0, "layout_changed", "")

    /** The collection that row [sectionId] of Home, or of [libraryId]'s page, shows; null for a hidden or any other row. */
    suspend fun rowCollection(owner: AuthScopeSnapshot, libraryId: Int?, sectionId: String): ApiResult<PinnableCollection?> =
        api.settings(owner, libraryId).map { rows -> rows.firstOrNull { it.id == sectionId && !it.hidden }?.rowCollection() }

    /** Whether Home, or [libraryId]'s page, shows a row of [collection]. */
    suspend fun showsCollection(owner: AuthScopeSnapshot, libraryId: Int?, collection: PinnableCollection): ApiResult<Boolean> =
        api.settings(owner, libraryId).map { it.show(collection) }

    /**
     * Add a row of [collection] to Home or [libraryId]'s page, or take it away.
     * The page is read again first, so changes made elsewhere since are kept.
     */
    suspend fun pinCollection(
        owner: AuthScopeSnapshot,
        libraryId: Int?,
        collection: PinnableCollection,
        title: String,
        pinned: Boolean,
    ): CollectionPinSave = pageLock(libraryId).withLock {
        if (libraryId == null) migrateLocked(owner)
        val layout = read(owner, libraryId)
        val saved = api.overrides(owner, libraryId)
        if (layout !is ApiResult.Success) return@withLock CollectionPinSave(!pinned, layout)
        if (saved !is ApiResult.Success) return@withLock CollectionPinSave(!pinned, saved)
        val rows = layout.data.rows
        if (!agree(rows, saved.data)) return@withLock CollectionPinSave(!pinned, layoutChanged())
        val change = collectionPinChange(collection, title, pinned, rows, saved.data, newId, layout.data.scopedReplace)
            ?: return@withLock CollectionPinSave(pinned)
        val result = api.replace(owner, change.overrides, change.listedIds.takeIf { layout.data.scopedReplace }, libraryId)
        // Read the page back either way: a save whose answer was lost may have landed.
        val after = api.settings(owner, libraryId).getOrNull()
        when {
            libraryId != null -> sections?.libraryLayoutChanged(libraryId, owner)
            after != null -> changes.confirmed(owner, after, gone = rows.map { it.id }.toSet() - after.map { it.id }.toSet())
            else -> changes.changed()
        }
        val shown = after?.show(collection)
        when {
            result is ApiResult.Success -> CollectionPinSave(shown ?: pinned)
            shown == pinned -> CollectionPinSave(pinned)
            // Refused outright, so nothing changed even if the page can't be read.
            shown == null && result is ApiResult.Error && result.code in 400..499 -> CollectionPinSave(!pinned, result)
            else -> CollectionPinSave(shown, result)
        }
    }

    /**
     * After a failed [save] for [layout]: the rows the server now has, or null
     * when they can't be read. A save whose reply was lost may still have
     * landed, or the layout changed elsewhere; when the rows differ from
     * [previous] (the rows last confirmed), the page refreshes as after a save.
     */
    internal suspend fun readBack(
        layout: ProfileHomeLayout,
        previous: List<ProfileSectionSetting>,
    ): List<ProfileSectionSetting>? {
        val rows = api.settings(layout.owner, layout.libraryId).getOrNull() ?: return null
        if (!rows.sameHomeLayout(previous)) confirmed(layout.owner, layout.libraryId, rows, previous)
        return rows
    }

    /** Brings back the server's layout of the page. The caller holds [pageLock] and reads the page again. */
    internal suspend fun reset(layout: ProfileHomeLayout): ApiResult<Unit> {
        val owner = layout.owner
        val libraryId = layout.libraryId
        val result = api.reset(owner, libraryId)
        // The reply can be lost after the server reset the page. Then no override is left.
        if (result !is ApiResult.Success && api.overrides(owner, libraryId).getOrNull()?.isEmpty() != true) return result
        if (libraryId == null) {
            // Choices still waiting for their import would bring the old layout back.
            legacy?.retire(owner)
            changes.reset(owner)
        } else {
            sections?.libraryLayoutChanged(libraryId, owner)
        }
        return ApiResult.Success(Unit)
    }

    /** Of the rows [before], those not in [rows] left the page. Rows Home adds by itself, such as Next Up, are in neither. */
    private suspend fun confirmed(
        owner: AuthScopeSnapshot,
        libraryId: Int?,
        rows: List<ProfileSectionSetting>,
        before: List<ProfileSectionSetting>,
    ) {
        if (libraryId == null) changes.confirmed(owner, rows, gone = before.ids() - rows.ids())
        else sections?.libraryLayoutChanged(libraryId, owner)
    }
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun newOverrideId(): String = kotlin.uuid.Uuid.random().toString()
