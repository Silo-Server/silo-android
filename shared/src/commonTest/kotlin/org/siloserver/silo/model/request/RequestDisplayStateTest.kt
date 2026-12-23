package org.siloserver.silo.model.request

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.network.ApiResult

class RequestDisplayStateTest {

    @Test
    fun aProxyGatewayErrorIsUncertainButTheServersOwnProblemIsNot() {
        assertTrue(RequestMutationFailure.isUncertain(ApiResult.Error(504, "", "")))
        assertTrue(RequestMutationFailure.isUncertain(ApiResult.Error(502, "", "")))
        assertFalse(RequestMutationFailure.isUncertain(ApiResult.Error(503, "capability_unavailable", "Requests are unavailable.")))
        assertFalse(RequestMutationFailure.isUncertain(ApiResult.Error(500, "", "")))
    }
}
