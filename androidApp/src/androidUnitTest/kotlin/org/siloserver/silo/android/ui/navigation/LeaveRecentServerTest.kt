package org.siloserver.silo.android.ui.navigation

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.entity.DownloadEntity
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.downloads.OrphanedServerDataPurger
import org.siloserver.silo.model.server.CachedProfile
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.accountsOn
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository

/**
 * Add a server, then Back at its sign-in, on the app's own registry, token
 * manager and purger. Removing a server deletes its files and rows, so only
 * one that this visit saved may go.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class LeaveRecentServerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("leave-recent-server", Context.MODE_PRIVATE)
    private val transitions = DefaultIdentityTransitionBarrier()
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()
    private val http = HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) })

    @AfterTest
    fun tearDown() {
        db.close()
        http.close()
    }

    /** An older version signed out of the server and kept its downloads for the next account there. */
    @Test
    fun aRecentServerKeepsTheDownloadsNobodyClaimedYet() = runTest {
        val registry = upgradedFromOneAccountPerServer(signedIn = "home", signedOut = "old")
        assertEquals(listOf("old"), registry.entries.value.filter { it.legacyDataUnclaimed }.map { it.id })
        db.downloadDao().upsert(download(serverId = "old"))

        connectAndGoBack(registry, "https://old.example")

        assertEquals(setOf("home", "old"), registry.savedIds())
        assertEquals(emptySet(), purger(registry).purgeOnce())
        assertNotNull(db.downloadDao().get("old", "", "p1", 1))
    }

    @Test
    fun aServerSavedByThisVisitIsForgottenAndTheOpenProfileReturns() = runTest {
        val registry = upgradedFromOneAccountPerServer(signedIn = "home")
        val account = assertNotNull(registry.activeAccountId.value)
        registry.setCachedProfiles(account, listOf(CachedProfile(id = "main", name = "Main")))
        registry.setAccountProfileId(account, "main")

        assertEquals(Route.OnboardingTour.route, connectAndGoBack(registry, "https://new.example"))

        assertEquals(setOf("home"), registry.savedIds())
        assertEquals("main", registry.activeAccount.value?.profileId)
    }

    /** The browser came back and its account is being saved when Back is pressed. */
    @Test
    fun anAccountThatIsBeingSavedKeepsItsServer() = runTest {
        val saving = CountDownLatch(1)
        val mayFinish = CountDownLatch(1)
        var pauseSaves = false
        val registry = upgradedFromOneAccountPerServer(signedIn = "home") { editor ->
            if (pauseSaves) {
                saving.countDown()
                check(mayFinish.await(10, TimeUnit.SECONDS))
            }
            editor.commit()
        }
        var added = ""

        connectAndGoBack(registry, "https://new.example") { tokens, connected, goBack ->
            added = connected
            pauseSaves = true
            val signIn = async(Dispatchers.Default) {
                tokens.replaceAccountSession(connected, null, "new-session", "new-refresh", expiresIn = 3600)
            }
            assertTrue(saving.await(10, TimeUnit.SECONDS))
            // Runs until it has to wait for the save.
            val leaving = launch(start = CoroutineStart.UNDISPATCHED) { goBack() }
            mayFinish.countDown()
            signIn.await()
            leaving.join()
            assertEquals("new-session", tokens.getAccessTokenForScope(connected))
        }

        assertEquals(setOf("home", added), registry.savedIds())
        assertEquals(1, registry.accountsOn(added).size)
    }

    /** What server setup does with an address that answers, then Back on the sign-in it opens. Returns the next screen. */
    private suspend fun connectAndGoBack(
        registry: AndroidServerRegistry,
        url: String,
        atSignIn: suspend (TokenManager, connected: String, goBack: suspend () -> Unit) -> Unit = { _, _, goBack -> goBack() },
    ): String? {
        val tokens = EncryptedTokenManagerImpl(prefs, registry, identityTransitions = transitions)
        val auth = AuthRepository(AuthApi(http, ApiV2Gate.Unrestricted), tokens, serverRegistry = registry)
        val account = assertNotNull(registry.activeAccountId.value)
        val before = registry.beforeServerSetup(profileOpen = true)
        auth.setServerUrl(url, ServerContract.V2)
        val connected = assertNotNull(registry.activeServerId.value)
        assertNotEquals("home", connected)

        var next: String? = null
        atSignIn(tokens, connected) {
            next = registry.leaveNewServer(auth, NewServerSignIn(connected, before), mayReopenProfile = true, clearActiveProfile = {})
        }

        assertEquals("home", registry.activeServerId.value)
        assertEquals(account, registry.activeAccountId.value)
        assertEquals("home-session", tokens.getAccessToken())
        return next
    }

    /** The state a version with one account per server left behind, read by this one. */
    private fun upgradedFromOneAccountPerServer(
        signedIn: String,
        signedOut: String? = null,
        save: (SharedPreferences.Editor) -> Boolean = SharedPreferences.Editor::commit,
    ): AndroidServerRegistry {
        val servers = listOfNotNull(signedIn, signedOut).joinToString { """{"id":"$it","url":"https://$it.example"}""" }
        prefs.edit().clear()
            .putString(AndroidServerRegistry.KEY_REGISTRY_STATE, """{"entries":[$servers],"activeServerId":"$signedIn"}""")
            .putString("$signedIn.access_token", "$signedIn-session")
            .commit()
        return AndroidServerRegistry(prefs, transitions, save)
    }

    private fun AndroidServerRegistry.savedIds() = entries.value.map { it.id }.toSet()

    private fun TestScope.purger(registry: AndroidServerRegistry) = OrphanedServerDataPurger(
        registry = registry,
        purgeDao = db.serverPurgeDao(),
        storage = DownloadStorage(context),
        cancelDownload = {},
        scope = backgroundScope,
    )

    private fun download(serverId: String) = DownloadEntity(
        serverId = serverId, accountId = "", profileId = "p1", mediaFileId = 1, recordId = "record-1", contentId = "c1",
        title = "Episode 1", subtitle = null, posterUrl = null, posterThumbhash = null, year = null, seriesTitle = null,
        seasonNumber = null, episodeNumber = null, fileName = "file.mkv", container = "mkv", localUri = null, mediaType = "movie",
        overview = null, author = null, narrator = null, durationSeconds = null, chaptersJson = null, status = "completed",
        kind = "queued", fileSize = 0L, bytesSent = 0L, createdAt = "2026-06-16T00:00:00Z", completedAt = null, updatedAtMs = 1L,
    )
}
