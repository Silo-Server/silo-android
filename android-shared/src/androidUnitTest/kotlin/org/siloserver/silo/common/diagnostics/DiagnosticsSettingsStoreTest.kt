package org.siloserver.silo.common.diagnostics

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.model.server.AccountEntry

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsSettingsStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val bindingA = DiagnosticsBinding("server-a", "user-1")
    private val bindingB = DiagnosticsBinding("server-b", "user-1")

    @Test
    fun defaultsToAskAndNoticeBumpDemotesAlwaysButNotNever() = runTest {
        val store = newStore()

        assertEquals(DiagnosticsConsentMode.ASK, store.consent(bindingA, currentNoticeVersion = 1).mode)
        assertFalse(store.debugLogging())

        store.setConsent(bindingA, DiagnosticsConsentMode.ALWAYS, noticeVersion = 1)
        assertEquals(DiagnosticsConsentMode.ALWAYS, store.consent(bindingA, 1).mode)
        assertEquals(DiagnosticsConsentMode.ASK, store.consent(bindingA, 2).mode)

        store.setConsent(bindingA, DiagnosticsConsentMode.NEVER, noticeVersion = 2)
        assertEquals(DiagnosticsConsentMode.NEVER, store.consent(bindingA, 3).mode)
    }

    @Test
    fun consentIsBindingScopedAndDebugLoggingIsDeviceScoped() = runTest {
        val store = newStore()
        store.setConsent(bindingA, DiagnosticsConsentMode.ALWAYS, noticeVersion = 4)
        store.setDebugLogging(enabled = true)

        assertEquals(DiagnosticsConsentMode.ALWAYS, store.consent(bindingA, 4).mode)
        assertTrue(store.debugLogging())
        assertEquals(DiagnosticsConsentMode.ASK, store.consent(bindingB, 4).mode)
        assertTrue(store.debugLogging())
    }

    @Test
    fun corruptIndexesFailClosedThenRepairWithoutPermanentlyBlockingConsent() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            temporaryFolder.newFile("diagnostics-corrupt-index.preferences_pb")
        }
        dataStore.edit { preferences ->
            preferences[stringPreferencesKey("diagnostics.erasure_pending")] = "not-json"
            preferences[stringPreferencesKey("diagnostics.binding_index")] = "not-json"
        }
        var allEvidencePurges = 0
        val store = DiagnosticsSettingsStore(
            dataStore = dataStore,
            bindingPurger = NoOpBindingPurger,
            allEvidencePurger = DiagnosticsAllEvidencePurger { includeLiveCapture ->
                assertTrue(includeLiveCapture)
                allEvidencePurges += 1
            },
        )
        val pending = PendingReportBinding(
            serverInstanceId = bindingA.serverInstanceId,
            accountUserId = bindingA.accountUserId,
            ownershipGeneration = 1,
            destinationKind = DiagnosticsDestinationKind.HOSTED,
        )

        assertFalse(store.permitsUpload(pending, noticeVersion = 1, requireAlwaysConsent = false))
        assertTrue(store.bindingsForLocalServer("local-a").isEmpty())

        store.setConsent(bindingA, DiagnosticsConsentMode.ASK, noticeVersion = 1)

        assertEquals(1, allEvidencePurges)
        assertTrue(store.pendingErasureBindings().isEmpty())
        assertTrue(store.permitsUpload(pending, noticeVersion = 1, requireAlwaysConsent = false))
    }

    private fun newStore(): DiagnosticsSettingsStore {
        val scope = TestScope(UnconfinedTestDispatcher())
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            temporaryFolder.newFile("diagnostics-${System.nanoTime()}.preferences_pb")
        }
        return DiagnosticsSettingsStore(
            dataStore,
            NoOpBindingPurger,
            activeAccount = { AccountEntry("account-a", "local-a") },
        )
    }

    private companion object {
        val NoOpBindingPurger = DiagnosticsBindingPurger { _, _ -> }
    }
}
