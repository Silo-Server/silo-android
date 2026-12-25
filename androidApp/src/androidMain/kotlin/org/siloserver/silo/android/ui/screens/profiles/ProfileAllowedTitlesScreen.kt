package org.siloserver.silo.android.ui.screens.profiles

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.screens.auth.AuthColors
import org.siloserver.silo.android.ui.screens.auth.SiloTextField
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.allowedCollectionDetail
import org.siloserver.silo.common.ui.allowedTitleDetail
import org.siloserver.silo.model.profile.AllowanceKind
import org.siloserver.silo.model.profile.AllowedCollection
import org.siloserver.silo.viewmodel.ProfileAllowancesUiState
import org.siloserver.silo.viewmodel.ProfileAllowancesViewModel

/**
 * The titles and collections a limited profile may watch above its limit, over
 * the Edit Profile form so its unsaved changes stay. Each change here saves at
 * once. It can't be left while one is being saved.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProfileAllowedTitlesScreen(
    state: ProfileAllowancesUiState,
    viewModel: ProfileAllowancesViewModel,
) {
    BackHandler(onBack = viewModel::close)

    Column(modifier = Modifier.fillMaxSize().background(AuthColors.Background)) {
        TopAppBar(
            title = {
                Text(
                    text = stringResource(CommonR.string.web_profiles_allowedTitles_heading),
                    fontWeight = FontWeight.SemiBold,
                    color = AuthColors.OnBackground,
                )
            },
            navigationIcon = {
                IconButton(onClick = viewModel::close, enabled = !state.isSaving) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(CommonR.string.common_back),
                        tint = AuthColors.OnBackground,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = AuthColors.Background),
        )

        val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = bottomInset + 24.dp),
        ) {
            item(key = "search") {
                Secondary(stringResource(CommonR.string.web_profiles_allowedTitles_hint), Modifier.padding(bottom = 12.dp))
                SiloTextField(
                    value = state.query,
                    onValueChange = viewModel::onQueryChanged,
                    label = stringResource(CommonR.string.web_profiles_allowedTitles_searchLabel),
                    imeAction = ImeAction.Search,
                )
                when {
                    state.isSearching -> Spinner()
                    state.searchError != null -> Secondary(state.searchError!!.text(), Modifier.padding(top = 12.dp))
                    state.matches?.isEmpty() == true ->
                        Secondary(stringResource(CommonR.string.web_profiles_allowedTitles_noMatch), Modifier.padding(top = 12.dp))
                }
            }
            items(state.matches.orEmpty(), key = { "match/${it.id}" }) { title ->
                MatchRow(
                    name = title.title,
                    detail = allowedTitleDetail(title, throughCollection = title.id in state.throughCollection),
                    allowed = state.isAllowed(title),
                    enabled = !state.isBusy,
                    onAllow = { viewModel.allow(title) },
                )
            }

            item(key = "titles") {
                Heading(stringResource(CommonR.string.web_profiles_allowedTitles_heading))
                state.saveError?.let { Text(text = it.text(), fontSize = 12.sp, color = AuthColors.Error) }
                state.error?.let { error ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Secondary(error.text(), Modifier.weight(1f))
                        TextButton(onClick = viewModel::load) {
                            Text(stringResource(CommonR.string.common_retry), color = AuthColors.Primary)
                        }
                    }
                }
                if (state.hasNoTitles) {
                    Secondary(stringResource(CommonR.string.web_profiles_allowedTitles_none))
                }
            }
            items(state.titles.orEmpty(), key = { "title/${it.id}" }) { title ->
                val throughCollection = title.id in state.throughCollection
                RemovableRow(
                    name = title.title,
                    detail = allowedTitleDetail(title, throughCollection),
                    enabled = !state.isBusy,
                    onRemove = { viewModel.removeTitle(title.id) }.takeUnless { throughCollection },
                )
            }
            if (state.isLoading) item(key = "loading") { Spinner() }
            if (state.hasMoreTitles && !state.isLoading) {
                item(key = "more") {
                    TextButton(onClick = viewModel::loadMoreTitles, enabled = !state.isBusy) {
                        Text(stringResource(CommonR.string.web_profiles_allowedTitles_showMore), color = AuthColors.Primary)
                    }
                }
            }

            if (state.personalCollections.isNotEmpty() || state.serverCollections.isNotEmpty()) {
                item(key = "collections") { Heading(stringResource(CommonR.string.web_profiles_allowedTitles_collectionsHeading)) }
            }
            fun collectionRows(kind: AllowanceKind, collections: List<AllowedCollection>) =
                items(collections, key = { "${kind.name}/${it.id}" }) { collection ->
                    RemovableRow(
                        name = collection.name,
                        detail = allowedCollectionDetail(kind, collection),
                        enabled = !state.isBusy,
                        onRemove = { viewModel.removeCollection(kind, collection.id) },
                    )
                }
            collectionRows(AllowanceKind.PersonalCollection, state.personalCollections)
            collectionRows(AllowanceKind.ServerCollection, state.serverCollections)
        }
    }
}

@Composable
private fun MatchRow(name: String, detail: String, allowed: Boolean, enabled: Boolean, onAllow: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        NameAndDetail(name, detail, Modifier.weight(1f))
        TextButton(onClick = onAllow, enabled = enabled && !allowed) {
            Text(
                text = stringResource(
                    if (allowed) CommonR.string.web_profiles_allowedTitles_allowed else CommonR.string.web_profiles_allowedTitles_allow,
                ),
                color = if (allowed) AuthColors.OnSurfaceVariant else AuthColors.Primary,
            )
        }
    }
}

/** A null [onRemove] is a row that can't be removed here. */
@Composable
private fun RemovableRow(name: String, detail: String, enabled: Boolean, onRemove: (() -> Unit)?) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        NameAndDetail(name, detail, Modifier.weight(1f))
        if (onRemove != null) {
            IconButton(onClick = onRemove, enabled = enabled) {
                Icon(
                    imageVector = Icons.Filled.RemoveCircleOutline,
                    contentDescription = stringResourceWithNames(CommonR.string.web_profiles_allowedTitles_stopAllowing, name),
                    tint = AuthColors.Error,
                )
            }
        }
    }
}

@Composable
private fun NameAndDetail(name: String, detail: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(text = name, fontSize = 14.sp, color = AuthColors.OnSurface)
        Secondary(detail)
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text = text,
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        color = AuthColors.OnBackground,
        modifier = Modifier.padding(top = 24.dp, bottom = 8.dp).semantics { heading() },
    )
}

@Composable
private fun Secondary(text: String, modifier: Modifier = Modifier) {
    Text(text = text, fontSize = 12.sp, color = AuthColors.OnSurfaceVariant, modifier = modifier)
}

@Composable
private fun Spinner() {
    CircularProgressIndicator(
        color = AuthColors.Primary,
        strokeWidth = 2.dp,
        modifier = Modifier.padding(vertical = 12.dp).size(20.dp),
    )
}
