package org.siloserver.silo.android.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.screens.settings.SettingsNavigationRow
import org.siloserver.silo.android.ui.screens.settings.SettingsSearchField
import org.siloserver.silo.android.ui.screens.settings.SettingsSection
import org.siloserver.silo.android.ui.screens.settings.SettingsSectionHeader
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.settings.RecipeEntry
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.name
import org.siloserver.silo.common.ui.settings.recipeEntries
import org.siloserver.silo.common.ui.settings.summary
import org.siloserver.silo.common.ui.settings.theatreGlassCanvas
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.section.NewRow
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.RecipeDefinition
import org.siloserver.silo.model.section.RowCollection
import org.siloserver.silo.repository.RowSource
import org.siloserver.silo.repository.RowSources

/** The page a new row goes to. */
internal class AddRowPage(
    val name: String,
    val isHome: Boolean,
    val rows: List<ProfileSectionSetting>,
    /** Every library the viewer sees, for a Home row that keeps to some of them. */
    val libraries: List<UserLibrary>,
)

private sealed interface AddRowStep {
    data object Catalog : AddRowStep
    data class Recipe(val entry: RecipeEntry, val presetKey: String?) : AddRowStep
    data object Collections : AddRowStep
    data class Collection(val collection: RowCollection) : AddRowStep
    data object RowOfCollections : AddRowStep
}

/** Add Row: choose what the new row shows, then its name and options. */
@Composable
internal fun AddRowDialog(
    page: AddRowPage,
    /** The libraries whose collections can be added: the page's own, or all of them on Home. */
    collectionLibraries: List<UserLibrary>,
    onAdd: (NewRow) -> Unit,
    onDismiss: () -> Unit,
    sources: RowSources = koinInject(),
) {
    var recipes by remember { mutableStateOf(RowSource<RecipeDefinition>()) }
    var recipesTry by remember { mutableIntStateOf(0) }
    LaunchedEffect(recipesTry) {
        recipes = recipes.copy(isLoading = true)
        recipes = sources.recipes()
    }
    var collections by remember { mutableStateOf(RowSource<RowCollection>()) }
    var collectionsTry by remember { mutableIntStateOf(0) }
    LaunchedEffect(collectionLibraries, collectionsTry) {
        collections = collections.copy(isLoading = true)
        collections = sources.collections(collectionLibraries)
    }

    var steps by remember { mutableStateOf(listOf<AddRowStep>(AddRowStep.Catalog)) }
    fun open(step: AddRowStep) { steps = steps + step }
    // Keeps the search and the scroll position of the steps below the open one.
    val saved = rememberSaveableStateHolder()
    fun back() {
        saved.removeState(steps.size)
        if (steps.size > 1) steps = steps.dropLast(1) else onDismiss()
    }

    Dialog(
        onDismissRequest = ::back,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val step = steps.last()
        saved.SaveableStateProvider(steps.size) {
            when (step) {
                AddRowStep.Catalog -> AddRowCatalog(
                    page, recipes, { recipesTry++ }, collections, { collectionsTry++ }, ::open, ::back,
                )
                is AddRowStep.Recipe -> RecipeRowForm(page, step.entry, step.presetKey, onAdd, ::back)
                AddRowStep.Collections -> CollectionPicker(page, collections, { collectionsTry++ }, ::open, ::back)
                is AddRowStep.Collection -> CollectionRowForm(page, step.collection, onAdd, ::back)
                AddRowStep.RowOfCollections -> CollectionPostersForm(collections, { collectionsTry++ }, onAdd, ::back)
            }
        }
    }
}

/** One step's screen. [onAdd] puts Add in the top bar; it is off until [canAdd]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddRowScreen(
    title: String,
    onBack: () -> Unit,
    onAdd: (() -> Unit)? = null,
    canAdd: Boolean = true,
    content: LazyListScope.() -> Unit,
) {
    Scaffold(
        modifier = Modifier.fillMaxSize().theatreGlassCanvas().imePadding(),
        containerColor = Color.Transparent,
        topBar = {
            SiloTopBar(
                title = title,
                onBackClick = onBack,
                containerColor = Color.Transparent,
                centerTitle = true,
                actions = {
                    if (onAdd != null) {
                        TextButton(onClick = onAdd, enabled = canAdd) { Text(stringResource(CommonR.string.profiles_add)) }
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 680.dp).fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun AddRowCatalog(
    page: AddRowPage,
    recipes: RowSource<RecipeDefinition>,
    retryRecipes: () -> Unit,
    collections: RowSource<RowCollection>,
    retryCollections: () -> Unit,
    open: (AddRowStep) -> Unit,
    onBack: () -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val query = search.trim()
    val entries = recipeEntries(recipes.items)
    val onPage = stringResourceWithNames(CommonR.string.home_addRow_onPageBadge, page.name)
    fun badge(type: String) = onPage.takeIf { page.rows.any { !it.hidden && it.sectionType == type } }
    val matchingRecipes = if (query.isEmpty()) emptyList() else recipeMatches(entries, query)
    val matchingCollections = if (query.isEmpty()) emptyList() else collections.items.matching(query)

    AddRowScreen(stringResource(CommonR.string.home_customize_addRow), onBack) {
        item(key = "search") {
            SettingsSearchField(search, { search = it }, placeholder = stringResource(CommonR.string.home_addRow_searchPrompt))
        }
        if (query.isNotEmpty()) {
            if (matchingRecipes.isEmpty() && matchingCollections.isEmpty() && recipes.isComplete && collections.isComplete) {
                item(key = "none") { NoResults(query) }
            }
            if (matchingRecipes.isNotEmpty()) {
                item(key = "recipes") {
                    SettingsSection(stringResource(CommonR.string.home_addRow_sectionRows)) {
                        matchingRecipes.forEachIndexed { index, match ->
                            SettingsNavigationRow(
                                label = match.title,
                                description = match.subtitle,
                                value = badge(match.entry.recipe.type),
                                icon = match.entry.icon,
                                showDivider = index > 0,
                                onClick = { open(AddRowStep.Recipe(match.entry, match.presetKey)) },
                            )
                        }
                    }
                }
            }
            collectionSections(matchingCollections) { collection ->
                CollectionRow(collection, badge = onPage.takeIf { page.shows(collection) }) { open(AddRowStep.Collection(collection)) }
            }
            if (!recipes.isComplete) {
                item(key = "recipes-status") { SourceStatus(recipes, retryRecipes) }
            }
            // One spinner is enough while both load.
            if (!collections.isComplete && !(recipes.isLoading && collections.isLoading)) {
                item(key = "collections-status") {
                    SourceStatus(collections, retryCollections, CommonR.string.home_addRow_noCollectionsBody)
                }
            }
            return@AddRowScreen
        }
        item(key = "collections") {
            SettingsSection(stringResource(CommonR.string.collections_title)) {
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.home_addRow_aCollectionTitle),
                    description = stringResource(CommonR.string.home_addRow_aCollectionSubtitle),
                    value = collections.items.size.takeIf { it > 0 }?.let { LocaleFormat.integer(it) },
                    icon = Icons.Default.Collections,
                    showDivider = false,
                    onClick = { open(AddRowStep.Collections) },
                )
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.home_addRow_rowOfCollectionsTitle),
                    description = stringResource(CommonR.string.home_addRow_rowOfCollectionsSubtitle),
                    icon = Icons.Default.GridView,
                    onClick = { open(AddRowStep.RowOfCollections) },
                )
            }
        }
        if (entries.isEmpty()) {
            item(key = "status") { SourceStatus(recipes, retryRecipes) }
        }
        for ((group, members) in entries.groupBy { it.group }) {
            item(key = group) {
                SettingsSection(stringResource(group.title)) {
                    members.forEachIndexed { index, entry ->
                        SettingsNavigationRow(
                            label = entry.title,
                            description = entry.subtitle,
                            value = badge(entry.recipe.type),
                            icon = entry.icon,
                            showDivider = index > 0,
                            onClick = { open(AddRowStep.Recipe(entry, null)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollectionPicker(
    page: AddRowPage,
    collections: RowSource<RowCollection>,
    retry: () -> Unit,
    open: (AddRowStep) -> Unit,
    onBack: () -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val onPage = stringResourceWithNames(CommonR.string.home_addRow_onPageBadge, page.name)
    AddRowScreen(stringResource(CommonR.string.home_addRow_aCollectionTitle), onBack) {
        collectionChoices(collections, search, { search = it }, retry, CommonR.string.home_addRow_noCollectionsBody) { collection ->
            CollectionRow(collection, badge = onPage.takeIf { page.shows(collection) }) { open(AddRowStep.Collection(collection)) }
        }
    }
}

/** The search field and the collections under it, or why there are none. */
internal fun LazyListScope.collectionChoices(
    collections: RowSource<RowCollection>,
    search: String,
    onSearch: (String) -> Unit,
    retry: () -> Unit,
    emptyBody: Int,
    row: @Composable (RowCollection) -> Unit,
) {
    val query = search.trim()
    val shown = if (query.isEmpty()) collections.items else collections.items.matching(query)
    if (collections.items.isNotEmpty()) {
        item(key = "search") {
            SettingsSearchField(search, onSearch, placeholder = stringResource(CommonR.string.home_addRow_searchCollectionsPrompt))
        }
    }
    if (collections.error != null || collections.items.isEmpty()) {
        item(key = "status") { SourceStatus(collections, retry, emptyBody) }
    } else if (shown.isEmpty()) {
        item(key = "none") { NoResults(query) }
    }
    collectionSections(shown, row)
}

private fun LazyListScope.collectionSections(collections: List<RowCollection>, row: @Composable (RowCollection) -> Unit) {
    val (own, server) = collections.partition { it.libraryName == null }
    for ((title, group) in listOf(
        CommonR.string.home_addRow_sectionYourCollections to own,
        CommonR.string.home_addRow_sectionServerCollections to server,
    )) {
        if (group.isEmpty()) continue
        // A large server has hundreds of collections, so each is its own item.
        item(key = "header-$title") { SettingsSectionHeader(stringResource(title)) }
        items(group.size, key = { group[it].reference.toString() }) { row(group[it]) }
    }
}

private val RowSource<*>.isComplete get() = !isLoading && error == null

/** Loading, failed or empty. A failure that left something usable is one line above it. */
@Composable
private fun SourceStatus(source: RowSource<*>, retry: () -> Unit, emptyBody: Int? = null) {
    val error = source.error
    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
        when {
            source.isLoading -> CircularProgressIndicator(Modifier.size(28.dp))
            error != null -> ErrorView(
                message = if (emptyBody == null) error.text()
                    else "${stringResource(CommonR.string.home_addRow_loadCollectionsFailed)}\n${error.text()}",
                onRetry = retry,
                modifier = Modifier.fillMaxWidth(),
            )
            emptyBody != null -> EmptyStateView(
                title = stringResource(CommonR.string.home_addRow_noCollectionsTitle),
                subtitle = stringResource(emptyBody),
                icon = Icons.Default.Collections,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun NoResults(query: String) {
    Text(
        stringResourceWithNames(CommonR.string.settings_search_noResults, query),
        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
        textAlign = TextAlign.Center,
        color = TheatreGlassColors.SecondaryText,
    )
}

private fun List<RowCollection>.matching(query: String) =
    filter { it.title.contains(query, ignoreCase = true) || it.libraryName?.contains(query, ignoreCase = true) == true }

internal fun AddRowPage.shows(collection: RowCollection): Boolean {
    val row = NewRow.of(collection)
    return rows.any { !it.hidden && row.matches(it) }
}

private class RecipeMatch(val entry: RecipeEntry, val presetKey: String?, val title: String, val subtitle: String)

/** A recipe matches by its name or group, else by each of its presets, else by its description. */
@Composable
private fun recipeMatches(entries: List<RecipeEntry>, query: String): List<RecipeMatch> = entries.flatMap { entry ->
    val whole = listOf(RecipeMatch(entry, null, entry.title, entry.subtitle))
    fun String.matches() = contains(query, ignoreCase = true)
    if (entry.title.matches() || stringResource(entry.group.title).matches()) return@flatMap whole
    val presets = entry.recipe.presets.mapNotNull { preset ->
        val name = preset.name()
        val summary = preset.summary()
        when {
            !name.matches() && !summary.matches() -> null
            entry.recipe.presets.size == 1 -> RecipeMatch(entry, preset.key, entry.title, summary)
            else -> RecipeMatch(entry, preset.key, name, "${entry.title} · $summary")
        }
    }
    presets.ifEmpty { whole.takeIf { entry.subtitle.matches() }.orEmpty() }
}
