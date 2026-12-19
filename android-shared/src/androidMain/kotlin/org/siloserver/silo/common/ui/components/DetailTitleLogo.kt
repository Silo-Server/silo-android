package org.siloserver.silo.common.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import org.siloserver.silo.common.settings.LocalMissingTitleLogos
import org.siloserver.silo.common.settings.titleLogoUrl

/** Keeps one accessible title and the logo's space when artwork fails. */
@Composable
fun DetailTitleLogo(
    logoUrl: String?,
    title: String,
    logoHeight: Dp,
    logoModifier: Modifier,
    alignment: Alignment = Alignment.Center,
    textTitle: @Composable () -> Unit,
) {
    val url = titleLogoUrl(logoUrl)
    if (url == null) {
        textTitle()
        return
    }

    val missingLogos = LocalMissingTitleLogos.current
    // A new URL or profile owns a new request, including its callbacks.
    key(url, missingLogos) {
        val knownMissing = remember { missingLogos?.get(url) == true }
        var failed by remember { mutableStateOf(false) }
        Box(
            modifier = Modifier
                .heightIn(min = logoHeight)
                .clearAndSetSemantics { contentDescription = title },
            contentAlignment = Alignment.BottomStart,
        ) {
            if (!knownMissing) {
                // Keep the request in place so a later success can replace the text.
                ThumbhashImage(
                    url = url,
                    thumbhash = null,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    alignment = alignment,
                    transparent = true,
                    modifier = logoModifier.height(logoHeight),
                    onError = { failed = true },
                    onMissing = { missingLogos?.put(url, true) },
                    onSuccess = {
                        missingLogos?.remove(url)
                        failed = false
                    },
                )
            }
            if (knownMissing || failed) textTitle()
        }
    }
}
