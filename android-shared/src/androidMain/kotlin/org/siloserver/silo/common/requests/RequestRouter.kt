package org.siloserver.silo.common.requests

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.libraryItemToOpen
import org.siloserver.silo.repository.RequestsRepository

/** Selection-capable servers can offer other versions even for playable titles.
 * The request page keeps Open in Library as the primary action. */
class RequestRouter internal constructor(
    private val repository: RequestsRepository,
    private val featureStore: RequestsFeatureStore,
    private val openLibraryItem: () -> (String) -> Unit,
    private val openRequestDetail: () -> (mediaType: String, tmdbId: Int) -> Unit,
) {
    fun openResult(result: RequestMediaResult) {
        repository.cache.seed(result)
        open(result.libraryItemToOpen(), result.mediaType, result.tmdbId)
    }

    fun openRecord(record: MediaRequest) {
        open(record.libraryItemToOpen(), record.mediaType, record.tmdbId)
    }

    private fun open(libraryId: String?, mediaType: String, tmdbId: Int) {
        if (libraryId != null && featureStore.status.value?.selectionsSupported != true) openLibraryItem()(libraryId)
        else openRequestDetail()(mediaType, tmdbId)
    }
}

@Composable
fun rememberRequestRouter(
    repository: RequestsRepository,
    onLibraryItemClick: (String) -> Unit,
    onRequestDetailClick: (mediaType: String, tmdbId: Int) -> Unit,
    featureStore: RequestsFeatureStore,
): RequestRouter {
    val library = rememberUpdatedState(onLibraryItemClick)
    val detail = rememberUpdatedState(onRequestDetailClick)
    return remember(repository, featureStore) { RequestRouter(repository, featureStore, { library.value }, { detail.value }) }
}
