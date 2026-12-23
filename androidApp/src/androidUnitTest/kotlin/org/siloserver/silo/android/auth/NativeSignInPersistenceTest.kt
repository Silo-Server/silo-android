package org.siloserver.silo.android.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The on-disk native sign-in state that must survive process death: the
 * system can kill the app while the browser is open, and a fresh store over
 * the same preferences must still finish the flow. [SharedPrefsPendingNativeSignInStore.load]
 * drops anything it can't decode, so a serialization regression would lose
 * the callback silently; this test catches that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class NativeSignInPersistenceTest {
    private lateinit var prefs: SharedPreferences

    @BeforeTest
    fun setUp() {
        prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("native_sign_in_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @Test
    fun aPendingLinkSurvivesANewStoreWithEveryField() {
        SharedPrefsPendingNativeSignInStore(prefs).save(LINK)

        // A new process builds a new store over the same preferences.
        assertEquals(LINK, SharedPrefsPendingNativeSignInStore(prefs).load())
    }

    private companion object {
        val LINK = PendingNativeSignIn(
            purpose = NativeSignInPurpose.Link,
            serverEntryId = "entry-1",
            verifiedServerId = "server-1",
            startOrigin = "https://silo.test",
            appState = "app-state",
            codeVerifier = "code-verifier",
            providerName = "Keycloak",
            startedAtEpochMs = 1_759_300_000_000,
            loginSessionId = "login-1",
        )
    }
}
