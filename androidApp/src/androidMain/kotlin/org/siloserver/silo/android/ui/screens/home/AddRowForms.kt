package org.siloserver.silo.android.ui.screens.home

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.screens.settings.SettingsChoiceRow
import org.siloserver.silo.android.ui.screens.settings.SettingsIconTile
import org.siloserver.silo.android.ui.screens.settings.SettingsIndexedDropdownRow
import org.siloserver.silo.android.ui.screens.settings.SettingsRow
import org.siloserver.silo.android.ui.screens.settings.SettingsSection
import org.siloserver.silo.android.ui.screens.settings.SettingsSegmentedRow
import org.siloserver.silo.android.ui.screens.settings.SettingsStepperRow
import org.siloserver.silo.android.ui.screens.settings.SettingsSwitchRow
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.settings.RecipeEntry
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.details
import org.siloserver.silo.common.ui.settings.name
import org.siloserver.silo.common.ui.settings.summary
import org.siloserver.silo.model.section.NewRow
import org.siloserver.silo.model.section.RecipeOptions
import org.siloserver.silo.model.section.RecipePreset
import org.siloserver.silo.model.section.RowCollection
import org.siloserver.silo.model.section.choosesHolidays
import org.siloserver.silo.model.section.choosesSubject
import org.siloserver.silo.repository.RowSource

/** The name, variant and options of a row built from [entry]. */
@Composable
internal fun RecipeRowForm(page: AddRowPage, entry: RecipeEntry, presetKey: String?, onAdd: (NewRow) -> Unit, onBack: () -> Unit) {
    val type = entry.recipe.type
    val presets = entry.recipe.presets
    var preset by remember { mutableStateOf(presets.firstOrNull { it.key == presetKey } ?: presets.first()) }
    var options by remember { mutableStateOf(RecipeOptions.of(preset)) }
    // Null until the viewer types their own, so the name follows the variant.
    var typedName by remember { mutableStateOf<String?>(null) }
    var itemLimit by remember { mutableIntStateOf(NewRow.DEFAULT_ITEM_LIMIT) }
    var featured by remember { mutableStateOf(false) }
    val presetName = preset.name()
    val row = NewRow(type, typedName.orEmpty().trim().ifEmpty { presetName }, options.config(type, preset), itemLimit, featured)

    AddRowScreen(entry.title, onBack, onAdd = { onAdd(row) }, canAdd = options.isComplete(type, preset)) {
        item(key = "preview") {
            RowPreview(
                title = row.title,
                subtitle = preset.details(),
                note = when {
                    row.hiddenTwin(page.rows) != null -> CommonR.string.home_addRow_hiddenOnPageNote
                    page.rows.any(row::matches) -> CommonR.string.home_addRow_alreadyOnPageNote
                    else -> null
                }?.let { stringResourceWithNames(it, page.name) },
            ) { SettingsIconTile(entry.icon) }
        }
        if (presets.size > 1) {
            item(key = "variants") {
                SettingsSection(stringResource(variantTitle(type))) {
                    presets.forEach { choice ->
                        SettingsChoiceRow(
                            label = choice.name(),
                            description = choice.summary(),
                            selected = choice.key == preset.key,
                            onSelect = {
                                preset = choice
                                options = options.copy(subject = "")
                            },
                        )
                    }
                }
            }
        }
        item(key = "options") { RecipeOptionsSection(page, type, preset, options) { options = it } }
        item(key = "name") {
            NameSection(
                name = typedName ?: presetName,
                placeholder = presetName,
                footer = if (presets.size > 1 && typedName.isNullOrBlank()) stringResource(CommonR.string.home_addRow_rowNameFooter) else null,
                onName = { typedName = it.takeUnless { name -> name == presetName } },
            )
        }
        item(key = "display") {
            DisplaySection(page, itemLimit, { itemLimit = it }, featured, { featured = it }, CommonR.string.home_addRow_heroBannerRecipeFooter)
        }
    }
}

/** The name and options of a row that shows one collection. */
@Composable
internal fun CollectionRowForm(page: AddRowPage, collection: RowCollection, onAdd: (NewRow) -> Unit, onBack: () -> Unit) {
    var name by remember { mutableStateOf(collection.title) }
    var itemLimit by remember { mutableIntStateOf(NewRow.DEFAULT_ITEM_LIMIT) }
    var featured by remember { mutableStateOf(false) }
    val title = name.trim().ifEmpty { collection.title }
    val row = NewRow.of(collection).copy(title = title, itemLimit = itemLimit, featured = featured)
    AddRowScreen(
        title = stringResource(CommonR.string.home_addRow_collectionRowTitle),
        onBack = onBack,
        onAdd = { onAdd(row) },
    ) {
        item(key = "preview") {
            RowPreview(
                title = title,
                subtitle = collection.summary() ?: stringResource(CommonR.string.home_addRow_personalCollection),
                note = when {
                    row.hiddenTwin(page.rows) != null -> CommonR.string.home_addRow_hiddenOnPageNote
                    page.shows(collection) -> CommonR.string.home_addRow_alreadyPinnedNote
                    else -> null
                }?.let { stringResourceWithNames(it, page.name) },
            ) { CollectionPoster(collection) }
        }
        item(key = "name") { NameSection(name, collection.title) { name = it } }
        item(key = "display") {
            DisplaySection(page, itemLimit, { itemLimit = it }, featured, { featured = it }, CommonR.string.home_addRow_heroBannerCollectionFooter)
        }
    }
}

/** Picks and orders the collections of one row that shows them as posters. */
@Composable
internal fun CollectionPostersForm(
    collections: RowSource<RowCollection>,
    retry: () -> Unit,
    onAdd: (NewRow) -> Unit,
    onBack: () -> Unit,
) {
    val defaultName = stringResource(CommonR.string.collections_title)
    var name by remember { mutableStateOf(defaultName) }
    var chosen by remember { mutableStateOf(emptyList<RowCollection>()) }
    var search by remember { mutableStateOf("") }
    val full = chosen.size >= NewRow.MAX_COLLECTIONS
    AddRowScreen(
        title = stringResource(CommonR.string.home_addRow_rowOfCollectionsTitle),
        onBack = onBack,
        onAdd = { onAdd(NewRow.of(chosen, name.trim().ifEmpty { defaultName })) },
        canAdd = chosen.isNotEmpty(),
    ) {
        if (search.isBlank()) {
            item(key = "name") { NameSection(name, defaultName) { name = it } }
        }
        if (search.isBlank() && chosen.isNotEmpty()) {
            item(key = "chosen") {
                val count = stringResource(
                    CommonR.string.home_addRow_selectedCountOfMax,
                    LocaleFormat.integer(chosen.size), LocaleFormat.integer(NewRow.MAX_COLLECTIONS),
                )
                SettingsSection("${stringResource(CommonR.string.player_menu_selected)} · $count") {
                    chosen.forEachIndexed { index, collection ->
                        ChosenCollection(
                            collection = collection,
                            canMoveUp = index > 0,
                            canMoveDown = index < chosen.lastIndex,
                            onMove = { by ->
                                chosen = chosen.toMutableList().apply { add(index + by, removeAt(index)) }
                            },
                            onRemove = { chosen = chosen - collection },
                        )
                    }
                }
            }
        }
        collectionChoices(collections, search, { search = it }, retry, CommonR.string.home_addRow_noCollectionsPostersBody) { collection ->
            // Loading again after an error can bring new counts and posters for the same collection.
            val isChosen = chosen.any { it.reference == collection.reference }
            CollectionRowLayout(
                collection,
                Modifier
                    .alpha(if (full && !isChosen) 0.45f else 1f)
                    .toggleable(isChosen, enabled = isChosen || !full, role = Role.Checkbox) {
                        chosen = if (isChosen) chosen.filterNot { it.reference == collection.reference } else chosen + collection
                    },
            ) {
                Icon(
                    if (isChosen) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (isChosen) MaterialTheme.colorScheme.primary else TheatreGlassColors.SecondaryText,
                )
            }
        }
    }
}

@StringRes
private fun variantTitle(type: String): Int = when (type) {
    "trending_on_server" -> CommonR.string.home_addRow_controlTimeWindow
    "most_watched", "trending_discover" -> CommonR.string.home_addRow_controlPeriod
    "mood_collection" -> CommonR.string.home_addRow_controlMood
    "seasonal_themed" -> CommonR.string.settingsManifest_ui_theme_label
    "editorial_spotlight" -> CommonR.string.home_addRow_controlSpotlightOn
    "format_showcase" -> CommonR.string.detail_facts_format
    else -> CommonR.string.home_addRow_controlKind
}

private val listSorts = listOf(
    null to CommonR.string.detail_trackDefault,
    "added_at:desc" to CommonR.string.home_section_recentlyAdded,
    "added_at:asc" to CommonR.string.home_addRow_sortOldestAdded,
    "title:asc" to CommonR.string.home_addRow_sortTitleAsc,
    "title:desc" to CommonR.string.home_addRow_sortTitleDesc,
    "release_date:desc" to CommonR.string.home_addRow_sortNewestRelease,
    "release_date:asc" to CommonR.string.home_addRow_sortOldestRelease,
    "rating_imdb:desc" to CommonR.string.home_addRow_sortHighestImdb,
)

private val holidayNames = mapOf(
    "halloween" to CommonR.string.home_addRow_holidayHalloween,
    "christmas" to CommonR.string.home_addRow_holidayChristmas,
    "new_year" to CommonR.string.home_addRow_holidayNewYear,
    "valentines" to CommonR.string.home_addRow_holidayValentines,
    "st_patricks" to CommonR.string.home_addRow_holidayStPatricks,
    "easter" to CommonR.string.home_addRow_holidayEaster,
    "thanksgiving" to CommonR.string.home_addRow_holidayThanksgiving,
    "summer_blockbuster" to CommonR.string.home_section_seasonal_summer_blockbusters,
    "saturday_morning" to CommonR.string.home_addRow_holidaySaturdayMorning,
)

/** What this kind of row lets the viewer choose; nothing for most. */
@Composable
private fun RecipeOptionsSection(
    page: AddRowPage,
    type: String,
    preset: RecipePreset,
    options: RecipeOptions,
    onOptions: (RecipeOptions) -> Unit,
) {
    val offersLibraries = page.isHome && page.libraries.size > 1
    when (type) {
        "recently_added", "recently_released" -> if (offersLibraries) {
            SettingsSection(stringResource(CommonR.string.library_libraries)) {
                LibraryChoices(page, options.libraryIds) { onOptions(options.copy(libraryIds = it)) }
            }
        }
        "trending_discover" -> SettingsSection(stringResource(CommonR.string.home_addRow_sectionInclude)) {
            val kinds = listOf(null, "movie", "series")
            SettingsSegmentedRow(
                label = stringResource(CommonR.string.search_mediaTypePicker),
                options = listOf(
                    stringResource(CommonR.string.settingsManifest_ui_card_quick_actions_option_both),
                    stringResource(CommonR.string.boxSets_movies),
                    stringResource(CommonR.string.personal_filter_tvShows),
                ),
                selectedIndex = kinds.indexOf(options.mediaType),
                onIndexSelected = { onOptions(options.copy(mediaType = kinds[it])) },
                showDivider = false,
            )
        }
        "watchlist", "favorites" -> SettingsSection(stringResource(CommonR.string.home_addRow_sectionFilterSort)) {
            val kinds = listOf(
                null to stringResource(CommonR.string.settingsManifest_search_media_scope_option_all),
                "movie" to stringResource(CommonR.string.boxSets_movies),
                "series" to stringResource(CommonR.string.home_addRow_mediaShows),
                "audiobook" to stringResource(CommonR.string.library_kind_audiobooks),
            )
            ChoiceMenu(CommonR.string.search_mediaTypePicker, kinds, options.mediaType) { onOptions(options.copy(mediaType = it)) }
            val sorts = listSorts.map { (sort, label) -> sort to stringResource(label) }
            ChoiceMenu(CommonR.string.home_addRow_sortOrder, sorts, options.sort) { onOptions(options.copy(sort = it)) }
            if (offersLibraries) LibraryChoices(page, options.libraryIds) { onOptions(options.copy(libraryIds = it)) }
        }
        "returning_shows" -> SettingsSection(
            title = stringResource(CommonR.string.player_tracks_timing),
            footer = stringResource(CommonR.string.home_addRow_lookBackFooter),
        ) {
            SettingsStepperRow(
                label = stringResource(CommonR.string.home_addRow_lookBack),
                value = options.lookbackDays, range = 7..180, step = 7,
                valueText = pluralStringResource(CommonR.plurals.home_addRow_lookBackDays, options.lookbackDays, options.lookbackDays),
                onValueChange = { onOptions(options.copy(lookbackDays = it)) },
            )
        }
        "short_watches" -> SettingsSection(stringResource(CommonR.string.detail_facts_length)) {
            SettingsStepperRow(
                label = stringResource(CommonR.string.home_addRow_maxRuntime),
                value = options.maxMinutes, range = 30..180, step = 5,
                valueText = stringResource(CommonR.string.home_addRow_maxRuntimeMinutes, LocaleFormat.integer(options.maxMinutes)),
                onValueChange = { onOptions(options.copy(maxMinutes = it)) },
            )
        }
        "anniversaries" -> SettingsSection(stringResource(CommonR.string.home_addRow_sectionSchedule)) {
            SettingsStepperRow(
                label = stringResource(CommonR.string.home_addRow_milestone),
                value = options.milestoneYears, range = 1..25, step = 1,
                valueText = pluralStringResource(CommonR.plurals.home_addRow_milestoneInterval, options.milestoneYears, options.milestoneYears),
                onValueChange = { onOptions(options.copy(milestoneYears = it)) },
            )
        }
        "taste_match" -> SettingsSection(
            title = stringResource(CommonR.string.home_addRow_sectionGenreFilter),
            footer = stringResource(CommonR.string.home_addRow_genreFilterFooter),
        ) {
            InputRow(
                options.genre, stringResource(CommonR.string.home_addRow_anyGenrePlaceholder),
                label = stringResource(CommonR.string.home_addRow_sectionGenreFilter),
            ) { onOptions(options.copy(genre = it)) }
        }
        "editorial_spotlight" -> if (preset.choosesSubject) {
            SettingsSection(stringResource(CommonR.string.home_addRow_sectionSpotlight)) {
                SettingsSwitchRow(
                    label = stringResource(CommonR.string.home_addRow_rotateAutomatically),
                    checked = options.rotates,
                    onCheckedChange = { onOptions(options.copy(rotates = it)) },
                    showDivider = false,
                )
                if (options.rotates) {
                    val cadences = listOf(
                        "daily" to stringResource(CommonR.string.home_addRow_cadenceDaily),
                        "weekly" to stringResource(CommonR.string.home_addRow_cadenceWeekly),
                        "monthly" to stringResource(CommonR.string.home_addRow_cadenceMonthly),
                    )
                    ChoiceMenu(CommonR.string.home_addRow_howOften, cadences, options.cadence) { onOptions(options.copy(cadence = it)) }
                } else {
                    val who = stringResource(
                        when (preset.key) {
                            "es_actor" -> CommonR.string.home_addRow_actorNamePlaceholder
                            "es_studio" -> CommonR.string.home_addRow_studioNamePlaceholder
                            else -> CommonR.string.home_addRow_directorNamePlaceholder
                        },
                    )
                    InputRow(options.subject, who, label = who) { onOptions(options.copy(subject = it)) }
                }
            }
        }
        "seasonal_themed" -> if (preset.choosesHolidays) {
            val chosen = options.holidays
            SettingsSection(
                title = stringResource(CommonR.string.home_addRow_holidays),
                footer = stringResource(
                    if (chosen.isEmpty()) CommonR.string.home_addRow_holidaysPickerFooter else CommonR.string.home_addRow_holidaysFooter,
                ),
            ) {
                ExpandingChoices(
                    label = stringResource(CommonR.string.home_addRow_holidays),
                    summary = when (chosen.size) {
                        RecipeOptions.HOLIDAYS.size -> stringResource(CommonR.string.home_addRow_holidaysAllCount, LocaleFormat.integer(chosen.size))
                        0 -> stringResource(CommonR.string.account_downloads_none)
                        else -> RecipeOptions.HOLIDAYS.filter { it in chosen }.map { stringResource(holidayNames.getValue(it)) }.summary()
                    },
                    choices = RecipeOptions.HOLIDAYS.map { it to stringResource(holidayNames.getValue(it)) },
                    chosen = chosen,
                    onChosen = { onOptions(options.copy(holidays = it)) },
                )
            }
        }
    }
}

@Composable
private fun <T> ChoiceMenu(@StringRes label: Int, choices: List<Pair<T, String>>, chosen: T, onChoose: (T) -> Unit) {
    val index = choices.indexOfFirst { it.first == chosen }
    SettingsIndexedDropdownRow(
        label = stringResource(label),
        value = choices.getOrNull(index)?.second.orEmpty(),
        options = choices.map { it.second },
        selectedIndex = index,
        onIndexSelected = { onChoose(choices[it].first) },
    )
}

@Composable
private fun LibraryChoices(page: AddRowPage, chosen: Set<Int>, onChosen: (Set<Int>) -> Unit) {
    val all = stringResource(CommonR.string.home_addRow_allLibraries)
    ExpandingChoices(
        label = stringResource(CommonR.string.home_addRow_fromLibraries),
        summary = page.libraries.filter { it.id in chosen }.map { it.name }.ifEmpty { listOf(all) }.summary(),
        choices = page.libraries.map { it.id to it.name },
        chosen = chosen,
        onChosen = onChosen,
        all = all,
    )
}

/** "Movies, TV Shows +2" */
private fun List<String>.summary() = take(2).joinToString(", ") + if (size > 2) " +${LocaleFormat.integer(size - 2)}" else ""

/** A row that opens to a list of checkboxes. [all] clears them, which stands for every choice. */
@Composable
private fun <T> ExpandingChoices(
    label: String,
    summary: String,
    choices: List<Pair<T, String>>,
    chosen: Set<T>,
    onChosen: (Set<T>) -> Unit,
    all: String? = null,
) {
    var open by remember { mutableStateOf(false) }
    SettingsRow(label = label, value = summary, onClick = { open = !open }) {
        Icon(
            if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = stringResource(if (open) CommonR.string.downloads_entry_collapse else CommonR.string.downloads_entry_expand),
            tint = TheatreGlassColors.SecondaryText,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
    if (!open) return
    if (all != null) CheckRow(all, chosen.isEmpty()) { onChosen(emptySet()) }
    choices.forEach { (choice, name) ->
        CheckRow(name, choice in chosen) { onChosen(if (choice in chosen) chosen - choice else chosen + choice) }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onToggle: () -> Unit) {
    SettingsRow(label = label, modifier = Modifier.toggleable(checked, role = Role.Checkbox) { onToggle() }) {
        if (checked) Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun NameSection(name: String, placeholder: String, footer: String? = null, onName: (String) -> Unit) {
    val label = stringResource(CommonR.string.home_addRow_rowName)
    SettingsSection(label, footer = footer) {
        val clear: @Composable RowScope.() -> Unit = {
            if (name.isNotEmpty()) {
                IconButton(onClick = { onName("") }) {
                    Icon(
                        Icons.Filled.Cancel,
                        contentDescription = stringResource(CommonR.string.home_addRow_a11yClearRowName),
                        tint = TheatreGlassColors.SecondaryText,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        InputRow(name, placeholder, label, clear, onName)
    }
}

/** A text field that fills a settings row. */
@Composable
private fun InputRow(
    value: String,
    placeholder: String,
    label: String,
    trailing: @Composable RowScope.() -> Unit = {},
    onValue: (String) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = TheatreGlassColors.SecondaryText)
            }
            BasicTextField(
                value = value,
                onValueChange = { onValue(it.take(NewRow.MAX_TITLE_LENGTH)) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = TheatreGlassColors.PrimaryText),
                cursorBrush = SolidColor(TheatreGlassColors.PrimaryText),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                // A description would be read out in place of the typed text.
                modifier = Modifier.fillMaxWidth().semantics { if (value.isEmpty()) contentDescription = label },
            )
        }
        trailing()
    }
}

@Composable
private fun DisplaySection(
    page: AddRowPage,
    itemLimit: Int,
    onItemLimit: (Int) -> Unit,
    featured: Boolean,
    onFeatured: (Boolean) -> Unit,
    @StringRes heroFooter: Int,
) {
    SettingsSection(
        title = stringResource(CommonR.string.home_addRow_sectionDisplay),
        // Library pages have no hero.
        footer = if (page.isHome) stringResourceWithNames(heroFooter, page.name) else null,
    ) {
        SettingsStepperRow(
            label = stringResource(CommonR.string.home_addRow_itemsToShow),
            value = itemLimit, range = 5..50, step = 5,
            valueText = LocaleFormat.integer(itemLimit),
            onValueChange = onItemLimit,
        )
        if (page.isHome) {
            SettingsSwitchRow(stringResource(CommonR.string.home_addRow_heroBanner), featured, onFeatured)
        }
    }
}

@Composable
private fun RowPreview(title: String, subtitle: String, note: String?, art: @Composable () -> Unit) {
    SettingsSection(title = null, footer = note) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            art()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = TheatreGlassColors.SecondaryText)
            }
        }
    }
}

@Composable
private fun RowCollection.count(): String? = itemCount?.takeIf { it > 0 }?.let {
    pluralStringResource(CommonR.plurals.collections_itemCount, it, it, LocaleFormat.groupedCount(it))
}

/** "Movies · 12 items", "Personal · 4 items", or null for a personal collection of unknown size. */
@Composable
private fun RowCollection.summary(): String? {
    val count = count()
    return if (libraryName == null) count?.let { stringResource(CommonR.string.home_addRow_personalWithCount, it) }
        else listOfNotNull(libraryName, count).joinToString(" · ")
}

@Composable
private fun CollectionPoster(collection: RowCollection) {
    Box(
        Modifier.size(34.dp, 51.dp).clip(RoundedCornerShape(6.dp)).background(TheatreGlassColors.GlassPressed),
        contentAlignment = Alignment.Center,
    ) {
        if (collection.posterUrl.isNullOrBlank()) {
            Icon(Icons.Filled.Collections, contentDescription = null, Modifier.size(16.dp), tint = TheatreGlassColors.SecondaryText)
        } else {
            ThumbhashImage(collection.posterUrl, collection.posterThumbhash, contentDescription = null, decodeSizePx = 160)
        }
    }
}

@Composable
internal fun CollectionRow(collection: RowCollection, badge: String?, onClick: () -> Unit) {
    CollectionRowLayout(collection, Modifier.clickable(role = Role.Button, onClick = onClick)) {
        if (badge != null) Text(badge, style = MaterialTheme.typography.bodySmall, color = TheatreGlassColors.SecondaryText, maxLines = 1)
    }
}

@Composable
private fun CollectionRowLayout(collection: RowCollection, modifier: Modifier, trailing: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(TheatreGlassColors.Glass).then(modifier)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CollectionPoster(collection)
        CollectionText(collection)
        trailing()
    }
}

@Composable
private fun RowScope.CollectionText(collection: RowCollection) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            collection.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        val detail = listOfNotNull(collection.libraryName, collection.count()).joinToString(" · ")
        if (detail.isNotEmpty()) {
            Text(
                detail, style = MaterialTheme.typography.bodySmall, color = TheatreGlassColors.SecondaryText,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChosenCollection(
    collection: RowCollection,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMove: (Int) -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CollectionPoster(collection)
        CollectionText(collection)
        Row {
            SmallAction(Icons.Filled.ExpandLess, CommonR.string.settings_homeSections_moveEarlier, collection.title, canMoveUp) { onMove(-1) }
            SmallAction(Icons.Filled.ExpandMore, CommonR.string.settings_homeSections_moveLater, collection.title, canMoveDown) { onMove(1) }
            SmallAction(Icons.Filled.Cancel, CommonR.string.curation_removeValue, collection.title, true, onRemove)
        }
    }
}

@Composable
private fun SmallAction(icon: ImageVector, @StringRes label: Int, name: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(44.dp)) {
        Icon(icon, contentDescription = stringResourceWithNames(label, name), modifier = Modifier.size(20.dp))
    }
}
