package org.siloserver.silo.android.ui.screens.detail

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.OfflineMedia
import org.siloserver.silo.common.downloads.OfflineMediaResolver
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.common.R as CommonR

/** Play was tapped on a title that is also saved on this device. */
internal class DownloadedPlayChoice(
    val download: OfflineMedia,
    val onPlayDownload: () -> Unit,
    val onStream: () -> Unit,
)

/**
 * Finds this viewer's saved copy of a title: the file asked for when that one
 * is saved, otherwise any version of it. When the saved files can't be read
 * there is none, so Play still works.
 */
@Composable
internal fun rememberDownloadLookup(): suspend (contentId: String, fileId: Int?) -> OfflineMedia? {
    val resolver: OfflineMediaResolver = koinInject()
    val serverRegistry: ServerRegistry = koinInject()
    return remember(resolver, serverRegistry) {
        { contentId, fileId ->
            val entry = serverRegistry.activeEntry.value
            try {
                withContext(Dispatchers.IO) {
                    resolver.findLocalMedia(
                        serverId = entry?.id ?: DownloadEnqueuer.DEFAULT_SERVER_ID,
                        accountId = entry?.accountId.orEmpty(),
                        profileId = entry?.profileId ?: DownloadEnqueuer.DEFAULT_PROFILE_ID,
                        contentId = contentId,
                        requestedFileId = fileId,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("DownloadedPlayChoice", "Could not look up the saved copy", e)
                null
            }
        }
    }
}

/** The preset's name as the viewer's language writes it, also its bitrate unit. */
private val DownloadQuality.labelRes: Int
    get() = when (this) {
        DownloadQuality.Original -> CommonR.string.settingsManifest_downloads_default_quality_option_original
        DownloadQuality.Mbps20 -> CommonR.string.settingsManifest_downloads_default_quality_option_20mbps
        DownloadQuality.Mbps10 -> CommonR.string.settingsManifest_downloads_default_quality_option_10mbps
        DownloadQuality.Mbps5 -> CommonR.string.settingsManifest_downloads_default_quality_option_5mbps
        DownloadQuality.Mbps2 -> CommonR.string.settingsManifest_downloads_default_quality_option_2mbps
        DownloadQuality.Mbps1 -> CommonR.string.settingsManifest_downloads_default_quality_option_1mbps
    }

/** "Play Downloaded (10 Mbps · 2.1 GB)" or "Stream from Server", as on iPhone. */
@Composable
internal fun DownloadedPlayChoiceDialog(choice: DownloadedPlayChoice, onDismiss: () -> Unit) {
    val record = choice.download.sidecar.record
    val details = listOfNotNull(
        (record.effectiveQuality ?: record.quality)?.let { stringResource(DownloadQuality.fromWire(it).labelRes) },
        choice.download.sizeBytes.takeIf { it > 0 }?.let { formatBytes(it) },
    ).joinToString(" · ")
    SiloDialog(
        title = stringResource(CommonR.string.detail_offlineChoice_title),
        message = stringResource(CommonR.string.detail_offlineChoice_body),
        onDismissRequest = onDismiss,
        actions = listOf(
            SiloDialogAction(
                label = if (details.isEmpty()) {
                    stringResource(CommonR.string.detail_playDownloaded)
                } else {
                    stringResource(CommonR.string.detail_playDownloadedDetails, details)
                },
                style = SiloDialogActionStyle.Primary,
                onClick = {
                    onDismiss()
                    choice.onPlayDownload()
                },
            ),
            SiloDialogAction(
                label = stringResource(CommonR.string.detail_offlineChoice_stream),
                onClick = {
                    onDismiss()
                    choice.onStream()
                },
            ),
            SiloDialogAction(label = stringResource(CommonR.string.common_cancel), onClick = onDismiss),
        ),
    )
}
