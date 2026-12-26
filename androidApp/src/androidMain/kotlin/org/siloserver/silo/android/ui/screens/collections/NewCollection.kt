package org.siloserver.silo.android.ui.screens.collections

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.collections.mayHaveApplied
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CollectionRepository

data class NewCollectionUiState(
    val open: Boolean = false,
    val name: String = "",
    /** The profile's collections are loaded, so the dialog can create one. */
    val ready: Boolean = false,
    val isSaving: Boolean = false,
    val error: UiText? = null,
    /** The name of a create whose answer was lost, until the list shows whether it was made. */
    val unconfirmedName: String? = null,
    /** Goes up each time a collection is made, so the list can reload. */
    val created: Int = 0,
)

/** The New Collection dialog. It makes empty manual collections; smart ones need rules, which the web edits. */
class NewCollectionViewModel(private val repository: CollectionRepository) : ViewModel() {
    private val _uiState = MutableStateFlow(NewCollectionUiState())
    val uiState: StateFlow<NewCollectionUiState> = _uiState.asStateFlow()

    private var job: Job? = null
    private var session: CollectionRepository.Picker? = null
    private var knownIds = emptySet<String>()

    fun open() {
        if (_uiState.value.open) return
        session = null
        _uiState.update { NewCollectionUiState(open = true, created = it.created) }
        load()
    }

    fun close() {
        // A create already sent must report its result here.
        if (_uiState.value.isSaving) return
        job?.cancel()
        // After a lost response the collection may exist, so the list behind must reload.
        _uiState.update { NewCollectionUiState(created = it.created + if (it.unconfirmedName != null) 1 else 0) }
    }

    fun setName(name: String) = _uiState.update { it.copy(name = name) }

    /** Reads the profile's collections. After a lost response, this shows whether the collection was made. */
    fun load() {
        if (!_uiState.value.open || _uiState.value.isSaving) return
        job?.cancel()
        _uiState.update { it.copy(ready = false, error = null) }
        job = viewModelScope.launch {
            val current = session ?: repository.newCollection()
            session = current
            val result = current?.load()
            if (result.profileChanged()) forgetProfile()
            when {
                result == null -> fail(uiText(CommonR.string.error_permission_denied))
                result is ApiResult.Success -> {
                    val lost = _uiState.value.unconfirmedName
                    if (lost != null && result.data.any { it.id !in knownIds && it.name.trim() == lost }) {
                        finish()
                    } else {
                        knownIds = result.data.mapTo(mutableSetOf()) { it.id }
                        _uiState.update { it.copy(ready = true, unconfirmedName = null) }
                    }
                }
                else -> fail(
                    result.errorText(
                        if (result is ApiResult.Error && result.code == 403) CommonR.string.error_permission_denied
                        else CommonR.string.collections_error_loadCollections,
                    ),
                )
            }
        }
    }

    fun create() {
        val current = session ?: return
        val state = _uiState.value
        val name = state.name.trim()
        if (!state.ready || state.isSaving || name.isEmpty()) return
        _uiState.update { it.copy(isSaving = true, error = null) }
        job = viewModelScope.launch {
            val result = current.create(name)
            if (result is ApiResult.Success) {
                finish()
                return@launch
            }
            // The server may have made it. Read the list before another create.
            val lost = result.mayHaveApplied()
            val changed = result.profileChanged()
            if (changed) forgetProfile()
            _uiState.update {
                it.copy(
                    isSaving = false,
                    ready = !lost && !changed,
                    error = result.errorText(CommonR.string.catalog_error_unknown),
                    unconfirmedName = name.takeIf { lost },
                )
            }
        }
    }

    /** Another profile is active now. Its list can't show what happened to the old one's create. */
    private fun forgetProfile() {
        session = null
        _uiState.update { it.copy(unconfirmedName = null) }
    }

    private fun fail(error: UiText) = _uiState.update { it.copy(ready = false, error = error) }

    private fun finish() = _uiState.update { NewCollectionUiState(created = it.created + 1) }
}

private fun ApiResult<*>?.profileChanged() = this is ApiResult.Error && error == "identity_changed"

@Composable
internal fun NewCollectionDialog(state: NewCollectionUiState, viewModel: NewCollectionViewModel) {
    if (!state.open) return
    val canCreate = state.ready && !state.isSaving && state.name.isNotBlank()
    SiloDialog(
        title = stringResource(CommonR.string.collections_create_title),
        onDismissRequest = viewModel::close,
        actions = listOf(
            if (!state.ready && state.error != null) {
                SiloDialogAction(
                    label = stringResource(CommonR.string.common_retry),
                    onClick = viewModel::load,
                    style = SiloDialogActionStyle.Primary,
                )
            } else {
                SiloDialogAction(
                    label = stringResource(CommonR.string.collections_create_action),
                    onClick = viewModel::create,
                    style = SiloDialogActionStyle.Primary,
                    enabled = canCreate,
                )
            },
            SiloDialogAction(
                label = stringResource(CommonR.string.common_cancel),
                onClick = viewModel::close,
                enabled = !state.isSaving,
            ),
        ),
    ) {
        OutlinedTextField(
            value = state.name,
            onValueChange = viewModel::setName,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(CommonR.string.collections_create_nameLabel)) },
            enabled = !state.isSaving && state.unconfirmedName == null,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (canCreate) viewModel.create() }),
        )
        if (state.isSaving) LinearProgressIndicator(Modifier.fillMaxWidth())
        CollectionDialogError(state.error)
    }
}
