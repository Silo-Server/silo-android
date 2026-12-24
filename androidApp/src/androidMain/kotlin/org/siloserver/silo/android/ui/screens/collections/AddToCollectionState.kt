package org.siloserver.silo.android.ui.screens.collections

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CollectionRepository

/** One opening of the picker. Serialize edits so a reconciliation read cannot overwrite a later tap. */
internal class AddToCollectionState(
    private val repository: CollectionRepository,
    private val contentId: String,
    private val onMembershipChanged: (String) -> Unit = {},
) {
    private var picker: CollectionRepository.Picker? = null
    private var unconfirmed by mutableStateOf(emptySet<String>())
    var name by mutableStateOf("")
    var rows by mutableStateOf(emptyList<Collection>())
        private set
    var loading by mutableStateOf(true)
        private set
    var saving by mutableStateOf(false)
        private set
    var error by mutableStateOf<UiText?>(null)
        private set
    var needsReload by mutableStateOf(false)
        private set
    var changed = false
        private set

    val enabled get() = !loading && !saving && !needsReload

    suspend fun load() {
        if (saving) return
        loading = true
        error = null
        val session = picker ?: repository.picker(contentId)
        if (session == null) {
            needsReload = true
            error = uiText(CommonR.string.error_permission_denied)
        } else {
            picker = session
            refresh(session)
        }
        loading = false
    }

    private suspend fun refresh(session: CollectionRepository.Picker) {
        when (val result = session.load()) {
            is ApiResult.Success -> {
                val previous = rows.associateBy { it.id }
                rows = result.data.map { row ->
                    if (row.contains != null || row.id in unconfirmed) row
                    else row.copy(contains = previous[row.id]?.contains)
                }
                unconfirmed = rows.filter { it.contains == null && it.id in unconfirmed }.mapTo(mutableSetOf()) { it.id }
                needsReload = false
            }
            is ApiResult.Error, is ApiResult.NetworkError -> {
                needsReload = true
                val fallback = if (result is ApiResult.Error && result.code == 403) {
                    CommonR.string.error_permission_denied
                } else CommonR.string.collections_error_loadCollections
                error = result.errorText(fallback)
                if (result.invalidatesPicker()) rows = emptyList()
            }
        }
    }

    fun isUnconfirmed(row: Collection) = row.id in unconfirmed

    suspend fun create() {
        val session = picker ?: return
        val trimmed = name.trim()
        if (!enabled || trimmed.isEmpty()) return
        saving = true
        error = null
        try {
            when (val result = session.create(trimmed)) {
                is ApiResult.Success -> {
                    changed = true
                    name = ""
                    // Keep the new row even if adding the title fails. Retry only the PUT.
                    val row = result.data.copy(contains = false)
                    rows = listOf(row) + rows.filterNot { it.id == row.id }
                    write(session, row)
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    error = result.errorText(CommonR.string.catalog_error_unknown)
                    if (result.mayHaveApplied()) {
                        // Never replay a POST whose response was lost. Check the list first.
                        changed = true
                        val knownIds = rows.mapTo(mutableSetOf()) { it.id }
                        refresh(session)
                        if (needsReload || rows.any { it.id !in knownIds && it.name.trim().equals(trimmed, ignoreCase = true) }) {
                            name = ""
                        }
                    } else if (result.invalidatesPicker()) {
                        rows = emptyList()
                        needsReload = true
                    }
                }
            }
        } finally {
            saving = false
        }
    }

    suspend fun toggle(row: Collection) {
        val session = picker ?: return
        if (!enabled || isUnconfirmed(row) || row !in rows) return
        saving = true
        error = null
        try {
            write(session, row)
        } finally {
            saving = false
        }
    }

    private suspend fun write(session: CollectionRepository.Picker, row: Collection) {
        val add = row.contains != true
        when (val result = session.setMembership(row, add)) {
            is ApiResult.Success -> {
                changed = true
                onMembershipChanged(row.id)
                // An add from unknown membership may have been a no-op.
                val count = row.itemCount?.takeIf { row.contains != null }?.let {
                    (it + if (add) 1 else -1).coerceAtLeast(0)
                }
                rows = rows.map { if (it.id == row.id) it.copy(contains = add, itemCount = count) else it }
            }
            is ApiResult.Error, is ApiResult.NetworkError -> {
                val fallback = if (add) CommonR.string.catalog_error_unknown else CommonR.string.collections_error_removeItem
                error = result.errorText(fallback)
                if (result.mayHaveApplied()) {
                    changed = true
                    onMembershipChanged(row.id)
                    unconfirmed = unconfirmed + row.id
                    rows = rows.map { if (it.id == row.id) it.copy(contains = null, itemCount = null) else it }
                    refresh(session)
                } else if (result.invalidatesPicker()) {
                    rows = emptyList()
                    needsReload = true
                }
            }
        }
    }
}

/** The server may have applied a write whose answer was lost. Check before sending it again. */
internal fun ApiResult<*>.mayHaveApplied() = this is ApiResult.NetworkError ||
    (this is ApiResult.Error && (code >= 500 || code == 408 || error == "invalid_response"))

private fun ApiResult<*>.invalidatesPicker() = this is ApiResult.Error &&
    (error == "identity_changed" || code == 401 || code == 403 || code == 404)
