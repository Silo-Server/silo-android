package org.siloserver.silo.model.auth

import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PasswordChangeTest {

    @Test
    fun onlyATemporaryPasswordRefusalAsksForTheChange() {
        assertTrue(ApiResult.Error(403, PASSWORD_CHANGE_REQUIRED, "").isPasswordChangeRequired())
        assertFalse(ApiResult.Error(403, "permission_denied", "").isPasswordChangeRequired())
        assertFalse(ApiResult.Error(403, "profile_verification_required", "").isPasswordChangeRequired())
        assertFalse(ApiResult.Error(401, PASSWORD_CHANGE_REQUIRED, "").isPasswordChangeRequired())
    }
}
