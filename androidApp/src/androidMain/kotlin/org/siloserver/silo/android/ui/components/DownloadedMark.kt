package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.theme.SiloSuccess
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.downloads.DownloadMetadataStore
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.overlays.CardOverlays
import org.siloserver.silo.common.ui.components.WatchProgressBarDefaults
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.DownloadsRepository

/** The movies, episodes and books the active profile has saved on this device; see [rememberDownloadedContentIds]. */
val LocalDownloadedContentIds = compositionLocalOf<Set<String>> { emptySet() }

/**
 * Finished downloads only, so a transfer's progress never redraws a card.
 * Empty once the server says this profile may not download; while that is
 * unknown, such as offline, the files are still here to play. The files are
 * public, so each return to the app checks that they are still there.
 */
@Composable
fun rememberDownloadedContentIds(): Set<String> {
    val servers: ServerRegistry = koinInject()
    val savedDownloads: DownloadMetadataStore = koinInject()
    val storage: DownloadStorage = koinInject()
    val downloads: DownloadsRepository = koinInject()
    val active by servers.activeEntry.collectAsState()
    val capability by downloads.capability.collectAsState()
    val serverId = active?.id
    val profileId = active?.profileId
    val accountId = active?.accountId.orEmpty()
    if (serverId == null || profileId.isNullOrBlank() || capability?.isUsable == false) return emptySet()
    // Keyed on the owner, so the last profile's set is gone in the same frame as the switch.
    return key(serverId, accountId, profileId) {
        val saved by remember {
            savedDownloads.completedFiles(serverId, accountId, profileId)
                .map { files ->
                    files.filter { file ->
                        // A lookup that fails says nothing about the file, so the mark stays.
                        runCatching { storage.exists(serverId, accountId, profileId, file.mediaFileId) }.getOrDefault(true)
                    }.map { it.contentId }.toSet()
                }
                .flowOn(Dispatchers.IO)
        }.collectAsStateWithLifecycle(emptySet())
        saved
    }
}

/**
 * Marks a card whose title is saved on this device: a white arrow on green in
 * the artwork's bottom-right corner. Right in every language, as [CardOverlays]
 * keeps its badges in place, so the mark never lands on the bottom-left ones.
 */
@Composable
fun BoxScope.DownloadedMark(contentId: String?, clearsProgressBar: Boolean = false) {
    if (contentId == null || contentId !in LocalDownloadedContentIds.current) return
    Icon(
        imageVector = Icons.Default.ArrowDownward,
        contentDescription = stringResource(CommonR.string.shell_downloadButton_downloaded),
        tint = Color.White,
        modifier = Modifier
            .align(AbsoluteAlignment.BottomRight)
            .absolutePadding(right = 6.dp, bottom = if (clearsProgressBar) maxOf(6.dp, WatchProgressBarDefaults.BadgeClearance) else 6.dp)
            .size(18.dp)
            .shadow(4.dp, CircleShape)
            .background(SiloSuccess, CircleShape)
            .padding(3.dp),
    )
}
