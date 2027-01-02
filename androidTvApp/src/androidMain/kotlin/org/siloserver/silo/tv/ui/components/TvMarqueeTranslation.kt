package org.siloserver.silo.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.metadata.DescriptionTranslationController
import org.siloserver.silo.metadata.DescriptionTranslationPhase
import org.siloserver.silo.model.catalog.hasMachineTranslatedOverview
import org.siloserver.silo.model.feature.MetadataAiFeatureStore
import org.siloserver.silo.model.metadata.MetadataAiOnView
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.MetadataAiRepository

/**
 * How the focus marquee shows the rested item's description translation:
 * the landed text (if any), whether it is machine-translated, and whether a
 * translation of this item is running. Applied only to the item it names, so
 * one card's progress never shows on another.
 */
data class TvMarqueeTranslation(
    val contentId: String,
    val synopsis: String?,
    val machineTranslated: Boolean,
    val translating: Boolean,
)

/**
 * On-view description translation for the focus marquee, the Android TV
 * counterpart of the web Featured hero: in `auto` mode a Featured-section item
 * the viewer rests on translates once per (item, language), then its detail is re-read
 * until the server reports the description available. The marquee is never
 * focusable, so `button` mode leaves the action to the item's detail page.
 */
@Stable
internal class TvMarqueeTranslationState(
    private val repository: MetadataAiRepository,
    private val scope: CoroutineScope,
) {
    private val controller = DescriptionTranslationController(
        repository = repository,
        delayMs = { delay(it) },
    )
    val phase = controller.phase
    val runningContentId = controller.runningContentId

    private data class Landed(val overview: String?, val machineTranslated: Boolean, val pending: String?)

    /** Descriptions re-read while this feed was on screen, by content id. */
    private val landed = mutableStateMapOf<String, Landed>()
    private var translationJob: Job? = null
    private var newestRun = 0
    private var focusedContentId: String? = null
    private var failedPreflightContentId: String? = null
    val working = MutableStateFlow(false)

    fun onFocusChanged(contentId: String?) {
        if (focusedContentId != contentId) failedPreflightContentId = null
        focusedContentId = contentId
    }

    /** The feed was left, or another app is in front. The card in focus gets a fresh look on return. */
    fun close() {
        translationJob?.cancel()
        failedPreflightContentId = null
    }

    fun pendingLanguage(item: SectionItem): String? =
        if (item.contentId in landed) landed[item.contentId]?.pending
        else item.pendingTranslationLanguage?.takeIf { it.isNotBlank() }

    fun translateOnView(item: SectionItem, onLanded: () -> Unit) {
        if (working.value) return
        val contentId = item.contentId
        val hintedTarget = pendingLanguage(item) ?: return
        if (failedPreflightContentId == contentId || !controller.shouldAutoFire(contentId, hintedTarget)) return
        // A translation past its status only reads quietly; this card takes its place.
        translationJob?.cancel()
        val run = ++newestRun
        fun release() {
            if (run == newestRun) working.value = false
        }
        working.value = true
        translationJob = scope.launch {
            try {
                // Retained cards can still name the previous metadata language.
                // Read the current profile's description before queuing work.
                val owner = repository.captureAuthority()
                val latest = repository.refreshDetail(contentId, owner)
                currentCoroutineContext().ensureActive()
                if (latest !is ApiResult.Success || !repository.isCurrent(owner)) {
                    // Retry on refocus without repeatedly reading a failing endpoint
                    // while focus rests here. No translation claim has been consumed.
                    failedPreflightContentId = contentId
                    return@launch
                }
                fun publish(detail: org.siloserver.silo.model.catalog.ItemDetail) {
                    landed[contentId] = Landed(
                        overview = detail.overview?.takeIf { it.isNotBlank() },
                        machineTranslated = hasMachineTranslatedOverview(detail.machineTranslatedFields),
                        pending = detail.pendingTranslationLanguage?.takeIf { it.isNotBlank() },
                    )
                }
                publish(latest.data)
                val target = latest.data.pendingTranslationLanguage?.takeIf { it.isNotBlank() }
                if (target == null) {
                    onLanded()
                    return@launch
                }
                if (!controller.claimAutoFire(contentId, target)) return@launch
                controller.resetFailure()
                controller.translate(
                    contentId = contentId,
                    targetLanguage = target,
                    refetchPendingLanguage = { currentOwner ->
                        when (val result = repository.refreshDetail(contentId, currentOwner)) {
                            is ApiResult.Success -> if (repository.isCurrent(currentOwner)) {
                                currentCoroutineContext().ensureActive()
                                publish(result.data)
                                landed[contentId]?.pending
                            } else target
                            else -> target
                        }
                    },
                    onTranslated = { onLanded() },
                    onQuiet = ::release,
                )
            } finally {
                release()
            }
        }
    }

    fun presentation(item: SectionItem, phase: DescriptionTranslationPhase, runningId: String?): TvMarqueeTranslation {
        val asSent = item.asSent()
        val update = landed[item.contentId]
        return asSent.copy(
            synopsis = update?.overview ?: asSent.synopsis,
            machineTranslated = update?.machineTranslated ?: asSent.machineTranslated,
            translating = phase == DescriptionTranslationPhase.Translating && runningId == item.contentId,
        )
    }
}

/** The description the item arrived with, before any translation of it here. */
internal fun SectionItem.asSent() = TvMarqueeTranslation(
    contentId = contentId,
    synopsis = overview?.takeIf { it.isNotBlank() },
    machineTranslated = hasMachineTranslatedOverview(machineTranslatedFields),
    translating = false,
)

/**
 * Whether the marquee's item came from a Featured section (the section's
 * `featured` flag). Only those translate on view, matching the web client,
 * which translates the visible Featured slide only; cards in ordinary rows
 * keep their text and marker but never start a job when focus rests on them.
 * [TvMarqueeContent.id] is `"<section id>#<content id>"`.
 */
internal fun isFeaturedMarqueeContent(content: TvMarqueeContent?, sections: List<ResolvedSection>): Boolean =
    content != null && sections.any { section ->
        section.featured && content.id == "${section.id}#${content.contentId}"
    }

/** How long focus rests on a card before `auto` mode counts it as viewed. */
private const val TvMarqueeTranslateDwellMs = 1_000L

/** What decides whether the marquee's item translates now. */
private data class TvMarqueeOnView(
    val contentId: String?,
    val pending: String?,
    val onView: MetadataAiOnView,
    val busy: Boolean,
    val autoTranslate: Boolean,
)

/**
 * Drives [TvMarqueeTranslationState] for the item the marquee shows and returns
 * what the marquee should render for an item. [item] and [autoTranslate] are
 * read outside composition, so the frame that shows a new card doesn't compose
 * this again.
 */
@Composable
internal fun rememberTvMarqueeTranslation(
    item: () -> SectionItem?,
    /** Start on-view translation for this item; false only displays it. */
    autoTranslate: () -> Boolean,
    /** Called once a translation lands, to re-read the rows that hold the card. */
    onTranslated: () -> Unit = {},
): (SectionItem) -> TvMarqueeTranslation {
    val latestItem by rememberUpdatedState(item)
    val latestAutoTranslate by rememberUpdatedState(autoTranslate)
    val latestOnTranslated by rememberUpdatedState(onTranslated)
    val repository: MetadataAiRepository = koinInject()
    val metadataAiStore: MetadataAiFeatureStore = koinInject()
    val status by metadataAiStore.status.collectAsState()
    val language: org.siloserver.silo.domain.settings.CatalogLanguageRevision = koinInject()
    val languageRevision by language.revision.collectAsState()
    val scope = rememberCoroutineScope()
    val state = remember(repository, scope, languageRevision) { TvMarqueeTranslationState(repository, scope) }
    LifecycleResumeEffect(state) { onPauseOrDispose { state.close() } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase = state.phase.collectAsState()
    val runningId = state.runningContentId.collectAsState()
    val working by state.working.collectAsState()
    LaunchedEffect(state, lifecycle) {
        // Starts over when a running translation ends, so an item skipped
        // meanwhile gets its turn while the viewer is still resting on it.
        snapshotFlow {
            val shown = latestItem()
            TvMarqueeOnView(
                contentId = shown?.contentId,
                pending = shown?.let(state::pendingLanguage),
                onView = status.onView,
                busy = working || phase.value == DescriptionTranslationPhase.Translating,
                autoTranslate = latestAutoTranslate(),
            )
        }.collectLatest { view ->
            state.onFocusChanged(view.contentId)
            if (!view.autoTranslate || view.pending == null || view.onView != MetadataAiOnView.Auto) {
                return@collectLatest
            }
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(TvMarqueeTranslateDwellMs)
                // Focus may have moved on in this very frame.
                val shown = latestItem()?.takeIf { it.contentId == view.contentId && latestAutoTranslate() } ?: return@repeatOnLifecycle
                state.translateOnView(shown) { latestOnTranslated() }
            }
        }
    }
    return remember(state) { { shown -> state.presentation(shown, phase.value, runningId.value) } }
}
