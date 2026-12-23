package org.siloserver.silo.viewmodel

import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.RecommendationApi
import org.siloserver.silo.network.apiv2.TasteProfileV2Api
import org.siloserver.silo.network.apiv2.DiscoverV2Api
import org.siloserver.silo.repository.RecommendationRepository
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RecommendationsTasteOwnershipTest {
    private var owner=AuthScopeSnapshot("s","p","https://example.invalid","pin",identityGeneration=1)
    private val tokens=object:TokenManager by TokenManagerImpl(){override suspend fun snapshotCurrentScope(): AuthScopeSnapshot=owner}
    private var readHook:suspend ()->Unit={}
    private fun scenario(block:suspend TestScope.(RecommendationsViewModel)->Unit)=runTest {
        val dispatcher=StandardTestDispatcher(testScheduler);Dispatchers.setMain(dispatcher)
        val c=HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher=dispatcher
            addHandler {
                val body=if(it.url.encodedPath=="/api/v2/recommendations/taste-profile") {
                    readHook()
                    """{"top_genres":["Drama"],"favorite_directors":[],"signal_counts":{}}"""
                } else {
                    assertEquals("/api/v2/recommendations/discover",it.url.encodedPath)
                    """{"items":[{"type":"movie","title":"For You","kind":"for-you-main","items":[{"content_id":"movie-1","type":"movie","title":"Heat"}]}],"page":{"has_more":false}}"""
                }
                respond(body,HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
            }
        }))
        val store=ViewModelStore()
        try {
            val vm=RecommendationsViewModel(RecommendationRepository(RecommendationApi(c,taste=TasteProfileV2Api(c, tokens, ApiV2Gate.Unrestricted),discover=DiscoverV2Api(c, tokens, ApiV2Gate.Unrestricted))))
            store.put("recommendations",vm);block(vm)
        } finally {store.clear();c.close();Dispatchers.resetMain()}
    }
    @Test fun latePinNeverPublishesTaste()=scenario {vm->
        readHook={owner=owner.copy(profileToken="new")}
        runCurrent();assertNull(vm.uiState.value.tasteProfile);assertFalse(vm.uiState.value.isLoading)
        assertTrue(vm.uiState.value.sections.isEmpty())
    }
}
