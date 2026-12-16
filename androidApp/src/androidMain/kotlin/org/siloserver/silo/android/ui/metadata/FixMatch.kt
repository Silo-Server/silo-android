package org.siloserver.silo.android.ui.metadata

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.*
import org.siloserver.silo.network.apiv2.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.resolveArtworkUrl

private val knownIds = mapOf("imdb" to S.curation_fieldImdbId, "tmdb" to S.curation_fieldTmdbId, "tvdb" to S.curation_fieldTvdbId)

internal fun detectId(text: String): Pair<String, String>? {
    val raw = text.trim().lowercase()
    val imdb = Regex("""\btt[0-9]{5,10}\b""")
    if (imdb.matches(raw)) return "imdb" to raw
    val uri = runCatching { URI(if ("://" in raw) raw else "https://$raw") }.getOrNull() ?: return null
    val host = uri.host ?: return null
    fun domain(value: String) = host == value || host.endsWith(".$value")
    return when {
        domain("imdb.com") -> imdb.find(uri.path)?.let { "imdb" to it.value }
        domain("themoviedb.org") -> Regex("""/(?:movie|tv)/([0-9]+)\b""").find(uri.path)?.let { "tmdb" to it.groupValues[1] }
        domain("thetvdb.com") -> (Regex("""/(?:series|movies)/([0-9]+)\b""").find(uri.path)
            ?: Regex("""(?:^|&)id=([0-9]+)(?:&|$)""").find(uri.query.orEmpty()))?.let { "tvdb" to it.groupValues[1] }
        else -> null
    }
}

internal class MatchForm(private val target: MetadataTarget) {
    var library by mutableStateOf(target.library)
    var libraries by mutableStateOf<Map<String, String>>(emptyMap())
    var files by mutableStateOf<List<CurationFile>>(emptyList())
    var detail by mutableStateOf<JsonObject?>(null)
    var query by mutableStateOf(target.title)
    var year by mutableStateOf("")
    val ids = mutableStateMapOf<String, String>()
    val custom = mutableStateListOf<Pair<String, String>>()
    var results by mutableStateOf<MatchResults?>(null)
    var confirm by mutableStateOf<MatchCandidate?>(null)
    var searching by mutableStateOf(false)
    private var hints: MatchHints? = null
    private var generation = 0
    private var pending: Job? = null
    private var searched: JsonObject? = null

    fun invalidate() {
        generation++
        pending?.cancel()
        searching = false
        results = null
        searched = null
        confirm = null
    }

    fun editQuery(text: String) {
        invalidate()
        hints?.let { previous ->
            ids.keys.toList().filter { ids[it] == previous.ids[it] }.forEach(ids::remove)
            custom.removeAll { (key, value) -> value == previous.ids[key] }
            hints = null
        }
        query = text
    }

    fun request() = buildJsonObject {
        val detected = detectId(query)
        if (detected == null && query.isNotBlank()) put("title", query.trim())
        year.trim().toIntOrNull()?.takeIf { it in 1880..2100 }?.let { put("year", it) }
        for (key in knownIds.keys) {
            val value = if (detected?.first == key) detected.second else ids[key].orEmpty().trim()
            if (value.isNotBlank()) put("${key}_id", value)
        }
        val providers = custom.filter { it.first.isNotBlank() && it.second.isNotBlank() }
            .associate { it.first.trim().lowercase() to JsonPrimitive(it.second.trim()) }
        if (providers.isNotEmpty()) put("provider_ids", JsonObject(providers))
        library?.let { put("library_id", it) }
        put("limit", 500)
    }

    suspend fun load(panel: Panel) {
        if (panel.api.admin) {
            files = panel.api.files(target.id)
            val ids = files.map { it.library }.distinct().sortedBy { it.toLongOrNull() }
            // A single-library item opened from Home keeps its unscoped route.
            // A scope chosen here applies only to a split in that library.
            if (ids.size > 1) {
                val names = try {
                    panel.api.libraries().associate { it.id.toString() to it.name }
                } catch (_: CurationException) { emptyMap() }
                libraries = ids.associateWith { names[it].orEmpty() }
                if (library !in ids) library = ids.first()
            }
        }
        loadHints(panel)
    }

    suspend fun loadHints(panel: Panel) {
        invalidate()
        ids.clear()
        custom.clear()
        detail = panel.api.detail(target.id, library)
        val loaded = try {
            panel.api.hints(target.id, library)
        } catch (e: CurationException) {
            if ((e.failure as? ApiResult.Error)?.code == 422 && library == null) {
                panel.error = uiText(S.curation_libraryRequired)
                return
            }
            null
        }
        hints = loaded
        query = loaded?.title?.takeIf(String::isNotBlank) ?: detail?.string("title") ?: target.title
        year = loaded?.year?.takeIf { it > 0 }?.toString().orEmpty()
        loaded?.ids?.forEach { (k, v) -> if (k in knownIds) ids[k] = v else custom.add(k to v) }
    }

    suspend fun search(panel: Panel) {
        invalidate()
        val run = generation
        pending = currentCoroutineContext()[Job]
        val body = request()
        panel.error = null
        searching = true
        try {
            val answer = panel.api.search(target.id, body)
            currentCoroutineContext().ensureActive()
            if (run == generation && body == request()) {
                searched = body
                results = answer
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (run == generation) panel.error = e.userMessage()
        } finally {
            if (run == generation) {
                pending = null
                searching = false
            }
        }
    }

    fun valid(candidate: MatchCandidate) =
        candidate.ids.isNotEmpty() && searched == request() && results?.candidates?.contains(candidate) == true
}

@Composable
internal fun ColumnScope.FixMatch(panel: Panel) {
    val form = panel.match
    val scope = rememberCoroutineScope()
    val api = panel.api
    val target = panel.target
    fun search() { scope.launch { form.search(panel) } }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        if (form.detail == null) {
            panel.attempt { form.load(panel) }
            if (panel.error == null) search()
        }
    }
    if (panel.busy) {
        Text(stringResource(S.curation_loadingHints))
        return
    }
    if (form.detail == null) {
        TextButton(onClick = { retry++ }) { Text(stringResource(S.common_retry)) }
        return
    }
    val detail = form.detail!!
    val library = form.library
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            if (form.libraries.size > 1) {
                val options = form.libraries.mapValues { (id, name) -> name.ifBlank { stringResource(S.curation_library, id) } }
                Choice(S.curation_libraryScopeLabel, library.orEmpty(), options) { selected ->
                    if (selected != library) scope.launch {
                        form.library = selected
                        form.detail = null
                        panel.attempt { form.loadHints(panel) }
                        if (panel.error == null) search()
                    }
                }
            }
            val label = if (detail.string("status") == "unmatched") S.curation_unmatchedLabel else S.curation_currentlyMatchedHeader
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
            Text(listOf(detail.string("title"), detail.string("year")).filter(String::isNotBlank).joinToString(" · "))
            val files = form.files.filter { library == null || it.library == library }
            val paths = files.map { it.path }.ifEmpty {
                detail["versions"]?.jsonArray.orEmpty().map { it.jsonObject.string("file_name") }.filter(String::isNotBlank)
            }
            val folders = files.map { it.root }.filter(String::isNotBlank).distinct().ifEmpty {
                detail["folder_paths"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
            }
            if (folders.isNotEmpty()) Group(S.curation_localFoldersHeader) { SelectionContainer { Text(folders.joinToString("\n")) } }
            if (paths.isNotEmpty()) Group(S.curation_localFilesHeader) { SelectionContainer { Text(paths.joinToString("\n")) } }
        }
        item {
            OutlinedTextField(form.query, form::editQuery, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(S.curation_searchTitlePlaceholder)) })
            OutlinedTextField(form.year, { form.invalidate(); form.year = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(S.curation_fieldYear)) })
        }
        item {
            Group(S.curation_externalIdsDisclosure) {
                knownIds.forEach { (id, label) ->
                    OutlinedTextField(form.ids[id].orEmpty(), { form.invalidate(); form.ids[id] = it },
                        Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(label)) })
                }
                form.custom.forEachIndexed { index, entry ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(entry.first, { form.invalidate(); form.custom[index] = it to entry.second },
                            Modifier.weight(1f), label = { Text(stringResource(S.curation_providerKeyPlaceholder)) })
                        OutlinedTextField(entry.second, { form.invalidate(); form.custom[index] = entry.first to it },
                            Modifier.weight(1f), label = { Text(stringResource(S.curation_providerValuePlaceholder)) })
                        IconButton(onClick = { form.invalidate(); form.custom.removeAt(index) }) {
                            Icon(Icons.Default.Close, stringResource(S.curation_removeValue, entry.first))
                        }
                    }
                }
                TextButton(onClick = { form.custom.add("" to "") }) { Text(stringResource(S.curation_addProviderIdButton)) }
            }
        }
        item {
            Button(onClick = ::search, enabled = !form.searching && form.request().keys.any { it !in setOf("year", "limit", "library_id") },
                modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (form.searching) S.curation_searchingMatches else S.curation_searchButton))
            }
        }
        form.results?.let { result ->
            if (result.truncated) item { Text(stringResource(S.curation_truncatedResultsNotice)) }
            if (result.candidates.isEmpty()) item {
                Column {
                    Text(stringResource(S.curation_noMatchesTitle), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(S.curation_noMatchesMessage))
                }
            }
            items(result.candidates) { candidate ->
                Card(onClick = { if (form.valid(candidate)) form.confirm = candidate }, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        candidate.image?.let {
                            AsyncImage(resolveArtworkUrl(it, api.owner.serverUrl), null, Modifier.width(82.dp).aspectRatio(2f / 3f), contentScale = ContentScale.Crop)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(candidate.displayTitle, style = MaterialTheme.typography.titleMedium)
                            listOfNotNull(candidate.title, candidate.original, candidate.matched).distinct()
                                .firstOrNull { it != candidate.displayTitle && it.isNotBlank() }?.let { Text(it) }
                            Text(listOfNotNull(candidate.year.takeIf { it > 0 }?.toString(), candidate.score?.let { "${it.toInt()}%" },
                                candidate.sources.joinToString()).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
                            Text(candidate.ids.entries.joinToString { "${it.key.uppercase()} ${it.value}" }, style = MaterialTheme.typography.labelSmall)
                            candidate.reasons?.takeIf { it.isNotEmpty() }?.let { reasons ->
                                Text(reasons.joinToString { it.replace('_', ' ') }, style = MaterialTheme.typography.bodySmall)
                            }
                            candidate.overview?.let { Text(it, maxLines = 4, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }
        }
    }
    form.confirm?.let { candidate ->
        val unmatched = detail.string("status") == "unmatched"
        Confirm(if (unmatched) S.curation_applyMatchDefault else S.curation_replaceMatchAlertTitle,
            if (unmatched) candidate.displayTitle else stringResource(S.curation_replaceMessage, detail.string("title"), candidate.displayTitle),
            if (unmatched) S.curation_applyMatchDefault else S.curation_replaceMatchConfirm, { form.confirm = null }) {
            form.confirm = null
            scope.launch {
                panel.attempt {
                    check(form.valid(candidate))
                    val newId = api.apply(target.id, library, candidate)
                    panel.saved(S.curation_matchAppliedToast, newId, target.copy(library = library))
                }
            }
        }
    }
}
