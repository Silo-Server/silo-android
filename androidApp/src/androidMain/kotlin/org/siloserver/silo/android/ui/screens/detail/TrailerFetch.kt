package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.android.ui.theme.SiloSurfaceElevated
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.TrailerRailEntry
import org.siloserver.silo.model.catalog.trailerRailEntries
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.TrailerRefresh
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.network.isAccessRefusal
import org.siloserver.silo.repository.CatalogRepository
import kotlin.time.TimeSource

enum class TrailerFetchState(val message: Int? = null) {
    Hidden,
    Ready,
    Finding(CommonR.string.detail_trailerFetch_finding),
    Cooldown(CommonR.string.detail_trailerFetch_cooldown),
    Disabled(CommonR.string.detail_trailerFetch_disabled),
    Failed(CommonR.string.detail_trailerFetch_failed),
    NotFound(CommonR.string.detail_trailerFetch_notFound),
    NothingNew(CommonR.string.detail_trailerFetch_nothingNew),
    RateLimited(CommonR.string.detail_trailerFetch_rateLimited),
    Unplayable(CommonR.string.detail_trailerFetch_unplayable);

    val visible get() = this != Hidden
    val isFetching get() = this == Finding
}

@Composable
internal fun TrailerFetchStatusPill(state: TrailerFetchState, modifier: Modifier = Modifier) {
    val message = state.message ?: return
    Surface(
        modifier = modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        shape = CircleShape,
        color = SiloSurfaceElevated,
        contentColor = DetailPrimaryText,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.isFetching) {
                CircularProgressIndicator(Modifier.size(16.dp), color = DetailPrimaryText, strokeWidth = 2.dp)
            } else {
                Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Text(stringResource(message), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** Each detail route owns its refresh. Only the GETs may restart after leaving the page. */
internal class TrailerFetchController(
    private val scope: CoroutineScope,
    private val catalog: CatalogRepository,
    private val libraryId: Int?,
    private val ui: MutableStateFlow<ItemDetailUiState>,
) {
    private var job: Job? = null
    private var active = true
    private var pending: Poll? = null

    var revision = 0L
        private set

    /** A return or translation read started before a successful poll may still carry the old rail. */
    fun keepNewerRail(detail: ItemDetail, startedAt: Long): ItemDetail {
        val latest = ui.value.detail
        return if (revision != startedAt && latest?.contentId == detail.contentId) {
            detail.copy(videos = latest.videos, extras = latest.extras)
        } else detail
    }

    fun reset() {
        job?.cancel()
        pending = null
        show(TrailerFetchState.Hidden)
    }

    fun checkAvailability(detail: ItemDetail, owner: AuthScopeSnapshot?) {
        if (owner == null || !detail.supportsTrailerRefresh()) return
        if (ui.value.trailerFetch.visible || job?.isActive == true) return
        job = scope.launch {
            if (catalog.canRefreshTrailers(detail.type, owner).getOrNull() == true) {
                ensureActive()
                if (ui.value.detail?.contentId == detail.contentId) show(TrailerFetchState.Ready)
            }
        }
    }

    fun start(owner: AuthScopeSnapshot?) {
        val state = ui.value
        val detail = state.detail ?: return
        if (!active || owner == null || state.isProvisional || !detail.supportsTrailerRefresh()) return
        if (!state.trailerFetch.visible || state.trailerFetch.isFetching) return
        job?.cancel()
        show(TrailerFetchState.Finding)
        job = scope.launch {
            val response = catalog.refreshTrailers(detail.contentId, owner)
            ensureActive()
            when (response.getOrNull()) {
                TrailerRefresh.Queued -> {
                    pending = Poll(detail, owner)
                    if (active) observe()
                }
                TrailerRefresh.Cooldown -> finish(Poll(detail, owner).afterCooldown())
                TrailerRefresh.Disabled -> finish(TrailerFetchState.Disabled)
                null -> finish(response.failureState())
            }
        }
    }

    fun pause() {
        active = false
        if (pending != null) job?.cancel()
    }

    fun resume() {
        if (active) return
        active = true
        if (pending != null) job = scope.launch { observe() }
    }

    private suspend fun observe() {
        val poll = pending ?: return
        val outcome = withTimeoutOrNull(120_000L) { poll.awaitChange() } ?: poll.exhausted()
        currentCoroutineContext().ensureActive()
        pending = null
        finish(outcome)
    }

    private fun show(state: TrailerFetchState) = ui.update { it.copy(trailerFetch = state) }

    private suspend fun finish(state: TrailerFetchState) {
        show(state)
        if (state.message != null) {
            delay(3_000L)
            show(TrailerFetchState.Ready)
        }
    }

    private fun ApiResult<*>.failureState() = when {
        this is ApiResult.Error && (error == "identity_changed" || isAccessRefusal()) -> TrailerFetchState.Hidden
        this is ApiResult.Error && code == 429 -> TrailerFetchState.RateLimited
        else -> TrailerFetchState.Failed
    }

    private inner class Poll(val baseline: ItemDetail, val owner: AuthScopeSnapshot) {
        private val originalCards = baseline.cardKeys()
        private val originalVideos = baseline.videoKeys()
        private var last: ItemDetail? = null

        fun exhausted(): TrailerFetchState {
            val latest = last ?: return TrailerFetchState.Failed
            return if (latest.videoKeys().any { it !in originalVideos }) {
                TrailerFetchState.Unplayable
            } else if (baseline.hasTrailers()) {
                TrailerFetchState.NothingNew
            } else TrailerFetchState.NotFound
        }

        /** The check that started the cooldown may have found trailers after this page loaded. */
        suspend fun afterCooldown(): TrailerFetchState {
            val detail = catalog.getTrailerDetail(baseline.contentId, libraryId, owner).getOrNull()
            currentCoroutineContext().ensureActive()
            if (ui.value.detail?.contentId != baseline.contentId) return TrailerFetchState.Hidden
            return when {
                detail == null || detail.type != baseline.type -> TrailerFetchState.Cooldown
                publishNewCards(detail) -> TrailerFetchState.Ready
                baseline.hasTrailers() -> TrailerFetchState.NothingNew
                else -> TrailerFetchState.Cooldown
            }
        }

        private fun publishNewCards(detail: ItemDetail): Boolean {
            if (detail.cardKeys().all { it in originalCards }) return false
            // Keep the selected episode, playback progress and any concurrent metadata edits.
            revision++
            ui.update { it.copy(detail = it.detail?.copy(videos = detail.videos, extras = detail.extras)) }
            return true
        }

        suspend fun awaitChange(): TrailerFetchState {
            last = null
            val started = TimeSource.Monotonic.markNow()
            var stableReads = 0
            while (true) {
                delay(3_000L)
                // A failed or stalled read cannot confirm that the search found nothing.
                val previous = last
                last = null
                val response = catalog.getTrailerDetail(baseline.contentId, libraryId, owner)
                currentCoroutineContext().ensureActive()
                if (response is ApiResult.Error) {
                    if (response.isAccessRefusal() || response.code == 401 || response.code == 429 || response.code == 0) {
                        return response.failureState()
                    }
                    continue
                }
                val detail = response.getOrNull() ?: continue
                if (ui.value.detail?.contentId != baseline.contentId || detail.type != baseline.type) {
                    return TrailerFetchState.Hidden
                }
                if (publishNewCards(detail)) return TrailerFetchState.Ready
                stableReads = if (previous?.sameMetadataAs(detail) == true) stableReads + 1 else 0
                last = detail
                // A queued metadata lookup can leave the item unchanged for the first minute.
                if (stableReads >= 5 && started.elapsedNow().inWholeSeconds >= 60) return exhausted()
            }
        }
    }
}

private fun ItemDetail.supportsTrailerRefresh() = type == "movie" || type == "series"

/** Other extras don't count: beside only a featurette, "No trailers found" is still right. */
private fun ItemDetail.hasTrailers() = trailerRailEntries(this).any { it.kind == "trailer" || it.kind == "teaser" }

private fun ItemDetail.cardKeys() = trailerRailEntries(this).mapTo(mutableSetOf()) {
    when (it) {
        is TrailerRailEntry.Remote -> "youtube:${it.video.siteKey}"
        is TrailerRailEntry.Local -> it.key
    }
}

private fun ItemDetail.videoKeys() = videos.orEmpty().mapTo(mutableSetOf()) { it.site.lowercase() to it.siteKey }

private fun ItemDetail.extraKeys() = extras.orEmpty().mapTo(mutableSetOf()) { it.contentId }

private fun ItemDetail.sameMetadataAs(other: ItemDetail) =
    overview == other.overview && tagline == other.tagline &&
        posterUrl == other.posterUrl && backdropUrl == other.backdropUrl &&
        ratingTmdb == other.ratingTmdb && ratingImdb == other.ratingImdb &&
        videoKeys() == other.videoKeys() && extraKeys() == other.extraKeys()
