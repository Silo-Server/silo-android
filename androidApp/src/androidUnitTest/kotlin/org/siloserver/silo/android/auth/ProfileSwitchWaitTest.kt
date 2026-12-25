package org.siloserver.silo.android.auth

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Switch Profile waits for the server before it closes the profile. The one
 * that closes must be the one it started from, whatever a notification opened
 * meanwhile, and it must stay closed when the process ends right after. Uses
 * the real saved accounts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ProfileSwitchWaitTest {
    private val http = HttpClient(MockEngine { respond("", HttpStatusCode.NoContent) })

    @AfterTest fun tearDown() = http.close()

    /** Records what a cold start would find: only a commit reaches the disk here. */
    private class SlowDiskPrefs(private val memory: SharedPreferences) : SharedPreferences by memory {
        var disk: Map<String, *> = emptyMap<String, Any?>()
            private set

        /** Every earlier write has landed, as it has for a profile opened a while ago. */
        fun catchUp() {
            disk = HashMap(memory.all)
        }

        override fun edit(): SharedPreferences.Editor {
            val editor = memory.edit()
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
                val result = method.invoke(editor, *args.orEmpty())
                if (method.name == "commit") catchUp()
                if (result === editor) proxy else result
            } as SharedPreferences.Editor
        }
    }

    private fun prefs(name: String): SharedPreferences =
        RuntimeEnvironment.getApplication().getSharedPreferences(name, Context.MODE_PRIVATE).also { it.edit().clear().commit() }

    /** Sam's protected profile is open; Kit is signed in too, with a profile remembered. */
    private inner class Phone(private val saved: SharedPreferences, commit: (SharedPreferences.Editor) -> Boolean = SharedPreferences.Editor::commit) {
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(saved, barrier, commit)
        val tokens = EncryptedTokenManagerImpl(saved, registry, barrier)
        val profiles = ProfileRepository(ProfileApi(http, ApiV2Gate.Unrestricted), tokens, registry, identityTransitions = barrier)
        lateinit var server: String
        lateinit var sam: String
        lateinit var kit: String

        suspend fun signIn() = apply {
            server = registry.addOrUpdate("https://silo.example")
            kit = account("kit").also { profiles.selectProfile("kit-main") }
            sam = account("sam").also { profiles.selectProfile("sam-locked", "sam-proof") }
        }

        private suspend fun account(name: String) = requireNotNull(
            tokens.replaceAccountSession(
                serverId = server,
                accessToken = "$name-access",
                refreshToken = "$name-refresh",
                expiresIn = 3600,
                account = AccountSignIn(serverUserId = "u-$name", username = name),
            ),
        )

        val teardown = ProfileSwitchTeardown(
            profiles, idle(), idle(), ActiveProfileStore(profiles), idle(), idle(), idle(), idle(),
        )
    }

    /** Runs a switch whose playback stop is held up until [meanwhile] is done; returns whether the picker opened. */
    private suspend fun TestScope.switchWhile(phone: Phone, meanwhile: suspend () -> Unit): Boolean {
        val stopped = CompletableDeferred<Unit>()
        var pickerOpened = false
        val switch = async { phone.teardown.switchProfile(endPlayback = { stopped.await() }) { pickerOpened = true } }
        runCurrent()
        meanwhile()
        stopped.complete(Unit)
        val switched = switch.await()
        assertEquals(pickerOpened, switched)
        return pickerOpened
    }

    @Test
    fun anotherAccountOpenedDuringTheWaitStaysOpenAndTheFirstProfileStillCloses() = runTest {
        val phone = Phone(prefs("switch-other-account")).signIn()

        val pickerOpened = switchWhile(phone) { phone.registry.switchToAccount(phone.server, phone.kit, keepsProfile = true) }

        assertFalse(pickerOpened, "Kit's screens stay")
        assertEquals("kit-main", phone.tokens.getProfileId())
        phone.registry.switchToAccount(phone.server, phone.sam, keepsProfile = true)
        assertNull(phone.tokens.getProfileId(), "going back to Sam must ask who's watching")
        assertNull(phone.tokens.getProfileToken())
    }

    @Test
    fun anotherProfileOpenedDuringTheWaitStaysOpen() = runTest {
        val phone = Phone(prefs("switch-other-profile")).signIn()

        val pickerOpened = switchWhile(phone) { phone.profiles.selectProfile("sam-kids") }

        assertFalse(pickerOpened)
        assertEquals("sam-kids", phone.tokens.getProfileId())
        assertNull(phone.tokens.getProfileToken())
    }

    /** The gates drop what belongs to the open profile, such as its download list, so they must not run for the new one. */
    @Test
    fun aProfileThatOpensJustBeforeTheCloseKeepsItsOwnData() = runTest {
        val phone = Phone(prefs("switch-gap")).signIn()
        val opened = phone.profiles.captureIdentityScope()
        val changes = mutableListOf<Long>()
        val identityMoves = CompletableDeferred<Unit>()
        phone.barrier.installGate {
            changes += it.generation
            if (changes.size == 1) identityMoves.await()
        }

        val other = launch { phone.profiles.selectProfile("sam-kids") }
        runCurrent()
        val close = async { phone.profiles.closeProfile(opened) }
        runCurrent()
        assertEquals(1, changes.size, "the other switch has started")
        assertEquals("sam-locked", phone.tokens.getProfileId(), "but its profile is not open yet")
        identityMoves.complete(Unit)
        other.join()

        assertFalse(close.await())
        assertEquals("sam-kids", phone.tokens.getProfileId())
        assertEquals(1, changes.size, "only the other switch ran the gates")
        assertEquals(changes.single(), phone.barrier.generation.value)
    }

    @Test
    fun theProfileStaysClosedWhenTheProcessEndsRightAfter() = runTest {
        val slow = SlowDiskPrefs(prefs("switch-cold-start"))
        val phone = Phone(slow).signIn()
        slow.catchUp()
        assertTrue(slow.disk.values.any { it == "sam-proof" }, "the open profile's PIN proof is saved")

        assertTrue(switchWhile(phone) {})

        val cold = prefs("switch-cold-start-disk")
        cold.edit().apply {
            slow.disk.forEach { (key, value) ->
                when (value) {
                    is String -> putString(key, value)
                    is Long -> putLong(key, value)
                    is Int -> putInt(key, value)
                    is Boolean -> putBoolean(key, value)
                    else -> error("no copy for $key")
                }
            }
        }.commit()
        val registry = AndroidServerRegistry(cold)
        val tokens = EncryptedTokenManagerImpl(cold, registry)
        assertEquals("sam-access", tokens.getAccessToken(), "still signed in")
        assertNull(registry.activeEntry.value?.profileId)
        assertNull(tokens.getProfileId())
        assertNull(tokens.getProfileToken())
    }

    /** Android can recreate the activity, and with it the scope the switch runs in, at any moment. */
    @Test
    fun aSwitchCancelledDuringTheWriteStillClosesTheProfile() = runTest {
        var switch: Job? = null
        val phone = Phone(prefs("switch-cancelled"), commit = { editor -> editor.commit().also { switch?.cancel() } }).signIn()

        switch = launch { phone.teardown.switchProfile {} }
        switch.join()

        assertTrue(switch.isCancelled)
        assertNull(phone.registry.activeEntry.value?.profileId)
        assertNull(phone.tokens.getProfileId())
        assertNull(phone.tokens.getProfileToken())
    }

    /** Closing also deletes the diagnostics log, which must not hold up the screen. */
    @Test
    fun theProfileClosesOffTheScreensThread() = runTest {
        val phone = Phone(prefs("switch-thread")).signIn()
        var closedOn: Thread? = null
        phone.barrier.installGate { closedOn = Thread.currentThread() }

        assertTrue(switchWhile(phone) {})

        assertNotNull(closedOn)
        assertNotEquals(Thread.currentThread(), closedOn)
    }

    /** Leaving the profile open would be worse than a close that is only saved with the next write. */
    @Test
    fun aDiskThatRefusesTheWriteStillClosesTheProfileForThisProcess() = runTest {
        var saves = true
        val phone = Phone(prefs("switch-disk-full"), commit = { it.commit() && saves }).signIn()
        saves = false

        assertTrue(switchWhile(phone) {})
        assertNull(phone.tokens.getProfileId())
        assertNull(phone.tokens.getProfileToken())
    }

    /** Collaborators the switch doesn't depend on: they answer nothing and emit nothing. */
    private inline fun <reified T> idle(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else Unit
        } as T
}
