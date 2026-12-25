package org.siloserver.silo.android.ui.screens.reader.reflow

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.screens.reader.resolveReaderFile
import org.siloserver.silo.common.ebook.ReaderDisplaySettings
import org.siloserver.silo.common.ebook.ReaderSection
import org.siloserver.silo.model.book.BookFormat
import org.siloserver.silo.network.TokenManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR

/**
 * Orchestrates a reflowable-reader session: resolves the source file, builds a
 * [ReflowableSource], drives the [ReflowWebView] paginator, persists locators,
 * and maps tap-zones / pinch-zoom gestures onto page turns + text-scale nudges.
 *
 * Sections are loaded lazily (one at a time) so unseen sections are never
 * pre-rendered; book-level progress is estimated from per-section text lengths
 * via [SectionWeights]. Restore happens by re-paginating the saved section and
 * seeking to the saved page progression once the WebView reports its page count.
 * A place saved by another client is a locator this reader cannot read; the book
 * then opens at its share of the text ([initialProgress]).
 *
 * A place is reported only once the person has turned a page or jumped: opening
 * and closing a book is not reading, and must not move the saved place.
 */
@Composable
fun ReflowableReader(
    format: BookFormat,
    fileUrl: String,
    fileAuthority: org.siloserver.silo.network.DurableLoginAuthority? = null,
    settings: ReaderDisplaySettings,
    initialLocator: String?,
    initialProgress: Double,
    onLocatorChanged: (locationJson: String, progress: Double) -> Unit,
    onSectionsKnown: (List<ReaderSection>) -> Unit,
    onTextScaleNudge: (Float) -> Unit,
    jumpToLocation: String?,
    onJumpConsumed: () -> Unit,
    onToggleChrome: () -> Unit,
) {
    val context = LocalContext.current
    val okHttp = koinInject<OkHttpClient>()
    val tokenManager = koinInject<TokenManager>()
    val systemDark = isSystemInDarkTheme()

    val sourceResult by produceState<Result<ReflowableSource>?>(null, fileUrl, fileAuthority) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val file = resolveReaderFile(
                    context,
                    okHttp,
                    fileUrl,
                    tokenManager.getServerUrl(),
                    extension = format.wire,
                    authority = fileAuthority,
                    tokenManager = tokenManager,
                )
                buildReflowableSource(format, file, context.cacheDir)
            }
        }
    }

    val result = sourceResult
    if (result == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .toggleChromeOnTap(onToggleChrome),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
        return
    }
    result.exceptionOrNull()?.let { throwable ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .toggleChromeOnTap(onToggleChrome),
            contentAlignment = Alignment.Center,
        ) {
            Text(throwable.message ?: stringResource(CommonR.string.reader_error_openFailed), modifier = Modifier.padding(32.dp))
        }
        return
    }
    val source = result.getOrThrow()

    val weights = remember(source) { SectionWeights(source.sections.map { it.approxChars }) }

    LaunchedEffect(source) {
        onSectionsKnown(
            source.tableOfContents.map {
                ReaderSection(
                    index = it.sectionIndex,
                    title = it.title,
                    location = ReflowLocatorCodec.encode(
                        ReflowLocator(
                            it.sectionIndex,
                            0.0,
                            weights.bookProgression(it.sectionIndex, 0.0),
                        ),
                    ),
                )
            },
        )
    }

    val initialReflowLocator = remember(source) {
        ReflowLocatorCodec.decode(initialLocator)?.coerceForSectionCount(source.sections.size)
            ?: initialProgress.takeIf { it > 0.0 }?.let(weights::locatorAt)
    }
    var sectionIndex by remember(source) {
        mutableStateOf(initialReflowLocator?.sectionIndex ?: 0)
    }
    var pendingPageProgression by remember(source) {
        mutableStateOf(initialReflowLocator?.pageProgression ?: 0.0)
    }
    var latestPageProgression by remember(source) {
        mutableStateOf(pendingPageProgression)
    }
    var relocationGate by remember(source) {
        mutableStateOf(ReflowInitialRelocationGate(pendingPageProgression))
    }
    var pageCount by remember(source) { mutableStateOf(1) }
    var page by remember(source) { mutableStateOf(0) }
    var controller by remember(source) { mutableStateOf<ReflowController?>(null) }
    var webViewResetKey by remember(source) { mutableStateOf(0) }
    var hasMoved by remember(source) { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val sectionLoadFailed = stringResource(CommonR.string.reader_reflow_sectionLoadFailed)
    val loadSection: () -> Unit = {
        scope.launch {
            val html = source.html(sectionIndex) ?: "<p>${htmlEscape(sectionLoadFailed)}</p>"
            controller?.load(html, source.baseUrl(sectionIndex))
            controller?.applyStyle(settings.toReflowStyle(systemDark).toCss())
        }
    }

    // Drives the initial load (once the WebView is ready) and every section change.
    LaunchedEffect(sectionIndex, controller, source) {
        if (controller != null) loadSection()
    }

    // Apply an external TOC / bookmark jump by seeking to the decoded locator.
    // The effect on [sectionIndex] reloads the section; [pendingPageProgression]
    // is applied on the next `paginated` event.
    LaunchedEffect(jumpToLocation) {
        if (jumpToLocation != null) {
            ReflowLocatorCodec.decode(jumpToLocation)?.coerceForSectionCount(source.sections.size)?.let {
                sectionIndex = it.sectionIndex
                pendingPageProgression = it.pageProgression
                latestPageProgression = it.pageProgression
                relocationGate = ReflowInitialRelocationGate(it.pageProgression)
                hasMoved = true
            }
            onJumpConsumed()
        }
    }

    // Re-style live when display settings change.
    LaunchedEffect(settings, controller) {
        controller?.applyStyle(settings.toReflowStyle(systemDark).toCss())
    }

    val nextPage: () -> Unit = {
        hasMoved = true
        if (page < pageCount - 1) {
            controller?.goToPage(page + 1)
        } else if (sectionIndex < source.sections.lastIndex) {
            pendingPageProgression = 0.0
            latestPageProgression = 0.0
            relocationGate = ReflowInitialRelocationGate(0.0)
            sectionIndex++
        }
    }
    val prevPage: () -> Unit = {
        hasMoved = true
        if (page > 0) {
            controller?.goToPage(page - 1)
        } else if (sectionIndex > 0) {
            pendingPageProgression = 1.0
            latestPageProgression = 1.0
            relocationGate = ReflowInitialRelocationGate(1.0)
            sectionIndex--
        }
    }

    Box(
        modifier = Modifier.fillMaxSize(),
    ) {
        key(source, webViewResetKey) {
            ReflowWebView(
                modifier = Modifier.fillMaxSize(),
                resourceDirectoryName = source.resourceDirectoryName,
                onTap = { xFraction ->
                    when {
                        xFraction < 1f / 3f -> prevPage()
                        xFraction > 2f / 3f -> nextPage()
                        else -> onToggleChrome()
                    }
                },
                onScale = onTextScaleNudge,
                onReady = { c -> controller = c },
                onCrash = {
                    controller = null
                    pendingPageProgression = latestPageProgression
                    relocationGate = ReflowInitialRelocationGate(latestPageProgression)
                    webViewResetKey += 1
                },
                onEvent = { ev ->
                    when (ev) {
                        is ReflowEvent.Paginated -> {
                            pageCount = ev.pageCount.coerceAtLeast(1)
                            relocationGate.consumeInitialPageTarget(pageCount)?.let { target ->
                                controller?.goToPage(target)
                            }
                            pendingPageProgression = 0.0
                        }
                        is ReflowEvent.Relocated -> {
                            page = ev.page
                            latestPageProgression = ev.pageProgression
                            if (!relocationGate.shouldPersistRelocation(ev.page) || !hasMoved) return@ReflowWebView
                            val bp = weights.bookProgression(sectionIndex, ev.pageProgression)
                            onLocatorChanged(
                                ReflowLocatorCodec.encode(
                                    ReflowLocator(sectionIndex, ev.pageProgression, bp),
                                ),
                                bp,
                            )
                        }
                        ReflowEvent.Ready, is ReflowEvent.Error -> {}
                    }
                },
            )
        }
    }
}

private fun Modifier.toggleChromeOnTap(onToggleChrome: () -> Unit): Modifier =
    pointerInput(onToggleChrome) {
        detectTapGestures(onTap = { onToggleChrome() })
    }
