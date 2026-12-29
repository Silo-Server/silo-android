package org.siloserver.silo.model.request

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.network.ApiResult

class RequestDisplayStateTest {

    @Test
    fun theCurrentStepSaysWhatIsHappeningAndTheOthersKeepTheirNames() {
        fun titles(status: String) = RequestProgress.of(RequestDisplayState.OnTheWay, state = "processing", status = status)
            .let { progress -> RequestStep.entries.map(progress::stepTitle) }
        val names = RequestStep.entries.map { it.text }

        assertEquals(names.toMutableList().apply { set(2, UiText.Key(SharedString.RequestShortQueued)) }, titles("queued"))
        assertEquals(names.toMutableList().apply { set(2, UiText.Key(SharedString.RequestShortDownloading)) }, titles("downloading"))
    }

    @Test
    fun aProxyGatewayErrorIsUncertainButTheServersOwnProblemIsNot() {
        assertTrue(RequestMutationFailure.isUncertain(ApiResult.Error(504, "", "")))
        assertTrue(RequestMutationFailure.isUncertain(ApiResult.Error(502, "", "")))
        assertFalse(RequestMutationFailure.isUncertain(ApiResult.Error(503, "capability_unavailable", "Requests are unavailable.")))
        assertFalse(RequestMutationFailure.isUncertain(ApiResult.Error(500, "", "")))
    }
}
