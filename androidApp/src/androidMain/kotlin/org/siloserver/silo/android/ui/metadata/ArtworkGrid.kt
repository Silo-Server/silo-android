package org.siloserver.silo.android.ui.metadata

import org.siloserver.silo.android.ui.theme.SiloAccent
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
import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import coil3.compose.AsyncImage
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.android.ui.components.MediaActionMenu
import org.siloserver.silo.android.ui.components.MediaActionRow
import org.siloserver.silo.network.resolveArtworkUrl

private val slotLabels = mapOf(
    "poster" to S.curation_poster, "backdrop" to S.curation_backdrop,
    "logo" to S.curation_logo, "still" to S.curation_still,
)

private const val MAX_UPLOAD = 10 * 1024 * 1024

private suspend fun Panel.upload(resolver: ContentResolver, uri: Uri, slot: String) = attempt {
    val image = withContext(Dispatchers.IO) {
        val bytes = try {
            resolver.openInputStream(uri)?.use { stream ->
                val result = ByteArrayOutputStream()
                val buffer = ByteArray(65536)
                while (result.size() <= MAX_UPLOAD) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    result.write(buffer, 0, n)
                }
                result.toByteArray()
            }
        } catch (_: java.io.IOException) { null }
        when {
            bytes == null -> throw ImageError(S.curation_fileReadFailedError)
            bytes.isEmpty() -> throw ImageError(S.curation_emptyImage)
            bytes.size > MAX_UPLOAD -> throw ImageError(S.curation_tooLarge)
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val mime = options.outMimeType
        if (options.outWidth <= 0 || options.outHeight <= 0 || mime !in setOf("image/jpeg", "image/png", "image/webp")) {
            throw ImageError(S.curation_invalidImage)
        }
        bytes to mime
    }
    api.upload(target.id, slot, image.first, image.second)
    saved(S.curation_artworkUpdatedToast)
}

internal class ImageError(val label: Int) : Exception()

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ColumnScope.ArtworkGrid(panel: Panel) {
    val scope = rememberCoroutineScope()
    val api = panel.api
    val slots = panel.target.slots(panel.management.stills)
    val slot = panel.artworkSlot ?: slots.firstOrNull() ?: return
    val resolver = LocalContext.current.contentResolver
    val picked: (Uri?) -> Unit = { uri ->
        val destination = panel.pendingUploadSlot
        panel.pendingUploadSlot = null
        if (uri != null && destination != null && destination in slots) {
            scope.launch { panel.upload(resolver, uri, destination) }
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia(), picked)
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), picked)
    var menu by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        if (panel.images == null) panel.attempt {
            val result = api.images(panel.target.id)
            // The current reference can be an opaque storage key. Only a
            // catalog preview is fetchable when no provider row represents it.
            panel.artworkDetail = try {
                api.detail(panel.target.id, panel.target.library)
            } catch (_: CurationException) { null }
            panel.management.awaitCapabilities()
            panel.images = result
        }
    }
    val data = panel.images
    if (data == null) {
        if (panel.busy) Text(stringResource(S.curation_loadingArtwork))
        else TextButton(onClick = { retry++ }) { Text(stringResource(S.common_retry)) }
        return
    }
    val available = remember(data, slot) { data.items.filter { it.type == slot } }
    val current = remember(data, slot) {
        available.firstOrNull { it.isCurrent(data.current) } ?: run {
            val key = "${slot}_url"
            val preview = panel.artworkDetail?.string(if (slot == "still") "backdrop_url" else key)
            if (preview.isNullOrBlank() || data.current[key].isNullOrBlank()) null
            else CurationImage(slot, preview, data.current.getValue(key), "", "", 0, 0)
        }
    }
    var language by remember(slot) { mutableStateOf("") }
    var provider by remember(slot) { mutableStateOf("") }
    var selected by remember(slot, language, provider) { mutableStateOf<CurationImage?>(null) }
    val visible = available.filter {
        (provider.isBlank() || provider == it.provider) && when (language) {
            "" -> true
            "*" -> it.textless
            else -> it.language == language
        }
    }
    val cards = if (current != null && current !in available && language.isEmpty() && provider.isEmpty()) {
        listOf(current) + visible
    } else visible
    val preview = selected ?: current
    val ratio = if (slot == "poster") 2f / 3f else 16f / 9f
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        slots.forEach { type ->
            FilterChip(selected = slot == type, onClick = { panel.artworkSlot = type }, enabled = !panel.busy,
                label = { Text(stringResource(slotLabels.getValue(type))) })
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (slot == "poster") 96.dp else 142.dp),
        modifier = Modifier.weight(1f),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (preview != null && cards.size > 1) {
                    Preview(preview, api.owner.serverUrl, Modifier.fillMaxWidth().height(150.dp))
                }
                Text(stringResource(if (panel.management.capabilities?.slotLocks == true) S.curation_artworkNotice else S.curation_artworkLegacy),
                    style = MaterialTheme.typography.bodySmall)
                if (data.errors.isNotEmpty()) Text(stringResource(S.curation_providersFailed, data.errors.keys.joinToString()))
                val languages = mapOf("" to stringResource(S.curation_anyLanguage), "*" to stringResource(S.curation_textlessOnlyLabel)) +
                    available.filterNot { it.textless }.associate { it.language to Locale.forLanguageTag(it.language).displayName }
                val providers = mapOf("" to stringResource(S.curation_allProvidersLabel)) +
                    available.associate { it.provider to it.provider.uppercase() }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Choice(S.curation_language, language, languages) { language = it }
                    Choice(S.curation_filterMenuLabel, provider, providers) { provider = it }
                }
                if (visible.isEmpty()) Text(stringResource(if (available.isEmpty()) S.curation_noArtworkMessage else S.curation_emptyFilter))
            }
        }
        items(cards) { image ->
            val active = preview == image
            val shape = RoundedCornerShape(10.dp)
            Column(Modifier.selectable(selected = active, enabled = !panel.busy, onClick = { selected = image }),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Preview(image, api.owner.serverUrl, Modifier.fillMaxWidth().aspectRatio(ratio)
                    .then(if (active) Modifier.border(2.dp, Color.White, shape) else Modifier)
                    .padding(4.dp).clip(shape))
                Text(image.provider.uppercase().ifEmpty { stringResource(S.curation_currentBadge) },
                    style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val size = if (image.width > 0 && image.height > 0) "${image.width} × ${image.height}" else ""
                val lang = if (image.textless) stringResource(S.curation_textless) else image.language.uppercase()
                if (image.provider.isNotEmpty()) Text(
                    listOf(size, lang).filter(String::isNotBlank).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Box {
            OutlinedButton(onClick = { menu = true }, enabled = !panel.busy) {
                Icon(Icons.Default.Upload, null)
                Text(stringResource(S.curation_uploadMenuLabel))
            }
            MediaActionMenu(menu, { menu = false }) {
                MediaActionRow(
                    text = stringResource(S.curation_uploadFromPhotos),
                    icon = Icons.Outlined.PhotoLibrary,
                    accent = SiloAccent.Violet,
                ) {
                    menu = false
                    panel.pendingUploadSlot = slot
                    photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
                MediaActionRow(
                    text = stringResource(S.curation_uploadFromFiles),
                    icon = Icons.Outlined.FolderOpen,
                    accent = SiloAccent.Blue,
                ) {
                    menu = false
                    panel.pendingUploadSlot = slot
                    files.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
                }
            }
        }
        Button(enabled = !panel.busy && preview != null && !preview.isCurrent(data.current), onClick = {
            if (preview != null && !preview.isCurrent(data.current)) scope.launch {
                panel.attempt {
                    api.select(panel.target.id, preview)
                    panel.saved(S.curation_artworkUpdatedToast)
                }
            }
        }) { Text(stringResource(S.curation_apply)) }
    }
}

@Composable
private fun Preview(image: CurationImage, server: String, modifier: Modifier) {
    val model = remember(image, server) {
        val url = image.url
        when {
            url.startsWith("data:image/") -> runCatching { Base64.decode(url.substringAfter(','), Base64.DEFAULT) }.getOrNull()
            url.startsWith("/") && !url.startsWith("//") -> resolveArtworkUrl(url, server)
            url.startsWith("https://") || url.startsWith("http://") -> url
            else -> null
        }
    }
    AsyncImage(model, null, modifier, contentScale = ContentScale.Fit)
}
