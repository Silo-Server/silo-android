package org.siloserver.silo.common.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import org.siloserver.silo.common.R

/**
 * Tells TalkBack that a description translation started and that its text
 * arrived. A failed run stays silent, as on web. Draws nothing.
 *
 * It stays mounted while the page is open, because a live region is only heard
 * when it changes; the labels the viewer sees come and go. The words are
 * cleared again so they don't become an extra stop between the page's controls.
 *
 * It sits above its siblings: Compose hides a node from TalkBack when a list
 * drawn over it covers it, as the page would.
 */
@Composable
fun DescriptionTranslationAnnouncer(contentId: String, translating: Boolean, translated: Boolean) {
    val startedText = stringResource(R.string.detail_translation_translatingDescription)
    val translatedText = stringResource(R.string.detail_translation_translated)
    var started by remember(contentId) { mutableStateOf(false) }
    var announcement by remember(contentId) { mutableStateOf("") }
    LaunchedEffect(contentId, translating, translated) {
        announcement = when {
            translating -> startedText
            started && translated -> translatedText
            else -> ""
        }
        started = translating
        delay(ANNOUNCEMENT_MS)
        announcement = ""
    }
    Box(
        Modifier
            .zIndex(1f)
            .size(1.dp)
            .semantics {
                liveRegion = LiveRegionMode.Polite
                if (announcement.isNotEmpty()) contentDescription = announcement
            },
    )
}

private const val ANNOUNCEMENT_MS = 3_000L
