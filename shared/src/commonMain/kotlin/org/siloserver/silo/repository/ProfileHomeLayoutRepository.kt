package org.siloserver.silo.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.repository.port.HomeCachePort
import org.siloserver.silo.repository.port.NoOpHomeCachePort
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.ProfileSectionsV2Api
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.network.map

/** A confirmed change also applies to the last good Home while a refresh is unavailable. */
internal class ConfirmedHomeLayout(val owner: AuthScopeSnapshot, rows: List<ProfileSectionSetting>) {
    private val hidden = rows.filter { it.hidden }.mapTo(mutableSetOf()) { it.id }
    private val rank = rows.mapIndexed { index, row -> row.id to index }.toMap()
    val hasHiddenRows get() = hidden.isNotEmpty()

    fun arrange(sections: List<ResolvedSection>): List<ResolvedSection> {
        val visible = sections.filterNot { it.id in hidden }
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

    internal suspend fun confirmed(owner: AuthScopeSnapshot, rows: List<ProfileSectionSetting>) {
        val change = ConfirmedHomeLayout(owner, rows)
        cacheLock.withLock {
            latest = change
            _revision.update { it + 1 }
            // Also update the cache if Settings is the only screen alive.
            val artwork = cache.artworkFingerprint()
            val cached = cache.getCachedHomeV2(owner) ?: return
            val arranged = change.arrange(cached.sections)
            if (arranged != cached.sections && artwork == cache.artworkFingerprint()) {
                cache.cacheHomeV2(arranged, owner, artwork)
            }
        }
    }

    fun changed() {
        latest = null
        _revision.update { it + 1 }
    }
}

/** The acting profile's Home rows as it sees them, pinned to the profile they were read for. */
data class ProfileHomeLayout(
    val owner: AuthScopeSnapshot,
    val rows: List<ProfileSectionSetting>,
    val scopedReplace: Boolean,
)

/** Only a failure after starting the replacement can conceal a committed edit. */
internal data class HomeLayoutSave(
    val result: ApiResult<List<ProfileSectionSetting>>,
    val putAttempted: Boolean,
)

/**
 * Reads and writes the acting profile's Home row order and visibility on the
 * server. The server applies them to `/api/v2/home/sections` for that profile
 * on every device, and the admin sees and sets them in the profile's Home
 * sections card, so there is no device-local copy.
 */
class ProfileHomeLayoutRepository(
    private val api: ProfileSectionsV2Api,
    private val changes: HomeLayoutChanges,
    private val newId: () -> String = ::newOverrideId,
    private val legacy: LegacyHomeLayoutStore? = null,
) {
    /**
     * Held by every editor's saves and reads. The repository outlives each
     * editor, so an editor reopened while an earlier one still saves reads
     * the layout after that save, not before it.
     */
    internal val editorLock = Mutex()

    internal fun nextUpChanged() = changes.changed()

    suspend fun hasHiddenRows(owner: AuthScopeSnapshot): Boolean =
        api.homeSettings(owner).getOrNull()?.any { it.hidden } == true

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

    suspend fun load(): ApiResult<ProfileHomeLayout> {
        val owner = api.capture() ?: return noProfile()
        migrateLocked(owner)
        return read(owner)
    }

    private suspend fun read(owner: AuthScopeSnapshot): ApiResult<ProfileHomeLayout> {
        // Probe once per editor load. A failed probe must not silently turn
        // a scoped save into a replacement of the entire page.
        val scoped = when (val flags = api.supportsScopedReplace(owner)) {
            is ApiResult.Success -> flags.data
            is ApiResult.Error -> return flags
            is ApiResult.NetworkError -> return flags
        }
        return when (val rows = api.homeSettings(owner)) {
            is ApiResult.Success -> ApiResult.Success(ProfileHomeLayout(owner, rows.data, scoped))
            is ApiResult.Error -> rows
            is ApiResult.NetworkError -> rows
        }
    }

    /** Rebase the user's choices under editorLock. Another device may have saved since load(). */
    internal suspend fun save(
        layout: ProfileHomeLayout,
        edit: HomeSectionEdit,
        importing: Boolean = false,
    ): HomeLayoutSave {
        val owner = layout.owner
        val current = when (val read = api.homeSettings(owner)) {
            is ApiResult.Success -> read.data
            is ApiResult.Error -> return HomeLayoutSave(read, putAttempted = false)
            is ApiResult.NetworkError -> return HomeLayoutSave(read, putAttempted = false)
        }
        val saved = when (val read = api.homeOverrides(owner)) {
            is ApiResult.Success -> read.data
            is ApiResult.Error -> return HomeLayoutSave(read, putAttempted = false)
            is ApiResult.NetworkError -> return HomeLayoutSave(read, putAttempted = false)
        }
        if (importing && (saved.isNotEmpty() || current.any { it.customized || it.isCustom || it.hidden })) {
            return HomeLayoutSave(ApiResult.Error(0, "already_configured", ""), putAttempted = false)
        }
        val targets = edit.targetIds
        val rows = edit.applyTo(current, layout.rows) ?: return HomeLayoutSave(layoutChanged(), putAttempted = false)
        // The two reads aren't atomic. Never resurrect a removed row or
        // confirm a layout whose positions or visibility disagree with the overrides.
        val byRow = saved.associateBy { it.rowKey() }
        for (row in current) {
            val override = byRow[row.rowKey()]
            if (override?.removed == true || (override?.hidden ?: false) != row.hidden ||
                (override?.position != null && override.position != row.position) ||
                (row.isCustom && override == null)
            ) return HomeLayoutSave(layoutChanged(), putAttempted = false)
        }
        val overrides = buildHomeSectionOverrides(rows, saved, targets, edit.order != null, newId, layout.scopedReplace)
        val listedIds = if (layout.scopedReplace) targets.toList() else null
        val result = api.replaceHome(owner, overrides, listedIds).map {
            // The server appends replaced custom rows after untouched ones.
            // Equal positions can therefore change order even on a hide.
            val tied = edit.order == null && rows.indices.any { i ->
                val row = rows[i]
                row.isCustom && row.id in targets &&
                    (rows.getOrNull(i - 1)?.position == row.position || rows.getOrNull(i + 1)?.position == row.position)
            }
            val confirmed = if (tied) api.homeSettings(owner).getOrNull() ?: rows else rows
            changes.confirmed(owner, confirmed)
            confirmed
        }
        return HomeLayoutSave(result, putAttempted = true)
    }

    private fun layoutChanged() = ApiResult.Error(0, "layout_changed", "")

    /**
     * After a failed [save] for [owner]: the rows the server now has, or null
     * when they can't be read. A save whose reply was lost may still have
     * landed, or the layout changed elsewhere; when the rows differ from
     * [previous] (the rows last confirmed), Home re-reads as after a save.
     */
    suspend fun readBack(
        owner: AuthScopeSnapshot,
        previous: List<ProfileSectionSetting>,
    ): List<ProfileSectionSetting>? {
        val rows = (api.homeSettings(owner) as? ApiResult.Success)?.data ?: return null
        if (!rows.sameHomeLayout(previous)) changes.confirmed(owner, rows)
        return rows
    }

    // No message, so the editor shows its own translated load error.
    private fun noProfile() = ApiResult.Error(0, "identity_changed", "")
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun newOverrideId(): String = kotlin.uuid.Uuid.random().toString()
