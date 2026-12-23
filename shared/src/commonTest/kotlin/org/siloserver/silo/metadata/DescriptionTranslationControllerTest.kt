package org.siloserver.silo.metadata

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.model.metadata.MetadataAiStatus
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.MetadataAiApi
import org.siloserver.silo.repository.MetadataAiRepository

class DescriptionTranslationControllerTest {

    @Test
    fun aThrowingAuthorityCaptureDoesNotStrandTheTranslation() = runTest {
        val api = object : MetadataAiApi {
            override suspend fun status(): ApiResult<MetadataAiStatus> =
                ApiResult.NetworkError(IllegalStateException("not used"))

            override suspend fun translateDescription(
                contentId: String,
                targetLanguage: String,
                scope: org.siloserver.silo.network.AuthScopeSnapshot?,
            ): ApiResult<org.siloserver.silo.model.metadata.MetadataTranslationJob> =
                ApiResult.NetworkError(IllegalStateException("not used"))

            override suspend fun captureAuthority(): org.siloserver.silo.network.AuthScopeSnapshot? =
                throw IllegalStateException("token store unavailable")
        }
        val controller = DescriptionTranslationController(
            repository = MetadataAiRepository(api),
            delayMs = { },
        )

        controller.translate(
            contentId = "season-1",
            targetLanguage = "nl",
            refetchPendingLanguage = { null },
            onTranslated = { },
        )

        assertEquals(DescriptionTranslationPhase.Failed, controller.phase.value)
        assertEquals(null, controller.translatingContentId.value)
    }

    @Test
    fun throwingRefetchFailsInsteadOfStrandingTranslatingPhase() = runTest {
        val controller = DescriptionTranslationController(
            repository = MetadataAiRepository(FakeApi(ApiResult.Success(org.siloserver.silo.model.metadata.MetadataTranslationJob("1", "item", "movie-1", "nl", "pending")))),
            delayMs = { },
        )

        controller.translate(
            contentId = "movie-1",
            targetLanguage = "nl",
            refetchPendingLanguage = { throw IllegalStateException("detail fetch blew up") },
            onTranslated = { },
        )

        // A stuck Translating phase would block every future translate()
        // call on this controller; failures must land on Failed.
        assertEquals(DescriptionTranslationPhase.Failed, controller.phase.value)
    }
}

private class FakeApi(
    private val translateResult: ApiResult<org.siloserver.silo.model.metadata.MetadataTranslationJob>,
) : MetadataAiApi {
    override suspend fun status(): ApiResult<MetadataAiStatus> =
        ApiResult.NetworkError(IllegalStateException("not used"))

    override suspend fun translateDescription(
        contentId: String,
        targetLanguage: String,
        scope: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<org.siloserver.silo.model.metadata.MetadataTranslationJob> = translateResult
}
