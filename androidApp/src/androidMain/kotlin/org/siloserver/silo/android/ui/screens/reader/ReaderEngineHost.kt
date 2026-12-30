package org.siloserver.silo.android.ui.screens.reader

import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.screens.downloads.openDownloadTargetInExternalApp
import org.siloserver.silo.android.ui.screens.reader.reflow.ReflowableReader
import org.siloserver.silo.common.downloads.DownloadOpenTarget
import org.siloserver.silo.common.ebook.ReaderEngineKind
import org.siloserver.silo.common.ebook.ReaderSection
import org.siloserver.silo.model.ebook.EbookReadMode
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text

@Composable
fun ReaderEngineHost(
    state: ReaderUiState,
    onPageChanged: (Int) -> Unit,
    onPageCountKnown: (Int) -> Unit,
    onLocatorChanged: (String, Double) -> Unit,
    onSectionsKnown: (List<ReaderSection>) -> Unit,
    onTextScaleNudge: (Float) -> Unit,
    onJumpConsumed: () -> Unit,
    onToggleChrome: () -> Unit,
) {
    val engineKind = state.capabilities.engineKind
    val fileUrl = state.fileUrl
    val showExternalReadingPanel = shouldShowExternalReadingPanel(state)

    when {
        state.isLoading -> CenteredReaderMessage(stringResource(CommonR.string.reader_loading), onToggleChrome = onToggleChrome)
        showExternalReadingPanel -> ExternalReadingPanel(state = state, onToggleChrome = onToggleChrome)
        state.error != null -> CenteredReaderMessage(state.errorText(), onToggleChrome = onToggleChrome)
        fileUrl.isNullOrBlank() -> CenteredReaderMessage(
            stringResource(CommonR.string.reader_error_noFile),
            onToggleChrome = onToggleChrome,
        )
        else -> when (engineKind) {
            ReaderEngineKind.Reflowable -> ReflowableReader(
                format = state.format,
                fileUrl = fileUrl,
                fileAuthority = state.fileAuthority,
                settings = state.displaySettings,
                initialLocator = state.progressLocation,
                onLocatorChanged = onLocatorChanged,
                onSectionsKnown = onSectionsKnown,
                onTextScaleNudge = onTextScaleNudge,
                jumpToLocation = state.pendingJumpLocation,
                onJumpConsumed = onJumpConsumed,
                onToggleChrome = onToggleChrome,
            )
            ReaderEngineKind.FixedDocument -> PdfReader(
                fileUrl = fileUrl,
                fileAuthority = state.fileAuthority,
                title = state.title,
                initialPage = state.currentPage,
                onPageChanged = onPageChanged,
                onPageCountKnown = onPageCountKnown,
                onToggleChrome = onToggleChrome,
            )
            ReaderEngineKind.ComicManga -> ComicReader(
                fileUrl = fileUrl,
                fileAuthority = state.fileAuthority,
                title = state.title,
                initialPage = state.currentPage,
                onPageChanged = onPageChanged,
                onPageCountKnown = onPageCountKnown,
                onToggleChrome = onToggleChrome,
            )
            ReaderEngineKind.External -> CenteredReaderMessage(
                stringResource(CommonR.string.reader_error_unavailable),
                onToggleChrome = onToggleChrome,
            )
        }
    }
}

internal fun shouldShowExternalReadingPanel(state: ReaderUiState): Boolean =
    state.capabilities.engineKind == ReaderEngineKind.External &&
        state.readMode == EbookReadMode.ExternalOnly

@Composable
private fun ExternalReadingPanel(
    state: ReaderUiState,
    onToggleChrome: () -> Unit,
) {
    val context = LocalContext.current
    val strings = LocalResources.current
    val target = remember(state.localUri, state.localDisplayName, state.format) {
        DownloadOpenTarget.from(
            isComplete = !state.localUri.isNullOrBlank(),
            localUri = state.localUri,
            displayName = state.localDisplayName,
            container = state.format.wire,
        )
    }
    val formatLabel = state.formatDisplayName.ifBlank { state.format.displayName.text() }
    val thisFileLabel = stringResource(CommonR.string.reader_external_thisFile)
    val titleLabel = state.title.ifBlank { target?.displayName ?: thisFileLabel }
    val contentColor = LocalContentColor.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .toggleChromeOnTap(onToggleChrome)
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = titleLabel,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Text(
            text = formatLabel,
            style = MaterialTheme.typography.titleMedium,
            color = contentColor.copy(alpha = 0.72f),
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
        Text(
            text = state.errorText() ?: stringResource(CommonR.string.reader_external_hint),
            style = MaterialTheme.typography.bodyLarge,
            color = contentColor.copy(alpha = 0.72f),
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 12.dp, bottom = 24.dp),
        )
        Button(
            enabled = target != null,
            colors = ButtonDefaults.buttonColors(
                disabledContainerColor = contentColor.copy(alpha = 0.12f),
                disabledContentColor = contentColor.copy(alpha = 0.38f),
            ),
            onClick = {
                val openTarget = target ?: return@Button
                if (!openDownloadTargetInExternalApp(context, openTarget)) {
                    Toast.makeText(context, strings.getString(CommonR.string.reader_external_noApp), Toast.LENGTH_LONG).show()
                }
            },
        ) {
            Text(stringResource(CommonR.string.reader_external_open))
        }
    }
}

/** The error to show: translated when the view model wrote it, else the
 *  server or exception text as is. */
@Composable
private fun ReaderUiState.errorText(): String? {
    val error = error ?: return null
    return errorRes?.let { stringResource(it) } ?: error
}

@Composable
private fun CenteredReaderMessage(
    message: String?,
    onToggleChrome: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .toggleChromeOnTap(onToggleChrome),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = message ?: stringResource(CommonR.string.reader_error_unavailable),
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(32.dp),
        )
    }
}

private fun Modifier.toggleChromeOnTap(onToggleChrome: () -> Unit): Modifier =
    pointerInput(onToggleChrome) {
        detectTapGestures(onTap = { onToggleChrome() })
    }
