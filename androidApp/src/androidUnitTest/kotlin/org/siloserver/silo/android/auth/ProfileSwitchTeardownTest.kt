package org.siloserver.silo.android.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.settings.EpisodeSpoilerStore
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.common.settings.TitleArtStore
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A settings write waits out the flusher's debounce, and the flusher drops it
 * once its profile is no longer active. The phone switch has to push pending
 * writes before it leaves the shell, as the TV switch does.
 */
class ProfileSwitchTeardownTest {
    private val http = HttpClient(MockEngine { respond("", HttpStatusCode.NoContent) })

    @AfterTest fun tearDown() = http.close()

    @Test
    fun pendingSettingsAreFlushedBeforeLeavingTheShell() = runTest {
        val events = mutableListOf<String>()
        val settings = object : PlayerSettingsStore by idle<PlayerSettingsStore>() {
            override suspend fun flushPendingDeviceSettings() {
                events += "flush"
            }
        }
        val teardown = teardown(settings, onClear = { events += "clear:$it" })

        teardown.switchProfile { events += "leave" }

        assertEquals("flush", events.first())
        assertEquals("leave", events[1], "the shell is left only after the flush")
        assertEquals(
            setOf("clear:overlays", "clear:cards", "clear:seek", "clear:titleArt", "clear:spoilers"),
            events.drop(2).toSet(),
        )
    }

    /** Whoever holds the phone at Who's Watching must not get back in without the PIN. */
    @Test
    fun theProfileAndItsPinProofAreGoneBeforeThePickerOpens() = runTest {
        val tokens = TokenManagerImpl()
        tokens.setProfileIdentity("locked", "pin-proof")
        var atFlush: String? = null
        val settings = object : PlayerSettingsStore by idle<PlayerSettingsStore>() {
            override suspend fun flushPendingDeviceSettings() {
                atFlush = tokens.getProfileId()
            }
        }
        var atStop: String? = null
        var atPicker: Pair<String?, String?>? = null

        val switch = teardown(settings, tokens = tokens)
        switch.switchProfile(
            endPlayback = {
                delay(1_000)
                atStop = tokens.getProfileId()
            },
        ) { atPicker = runBlocking { tokens.getProfileId() to tokens.getProfileToken() } }

        assertEquals("locked", atFlush, "settings are pushed as the profile they were made on")
        assertEquals("locked", atStop, "playback ends as the profile it was playing for")
        assertEquals(null to null, atPicker)
    }

    @Test
    fun aFlushThatCannotFinishDoesNotBlockTheSwitch() = runTest {
        var left = false
        val settings = object : PlayerSettingsStore by idle<PlayerSettingsStore>() {
            override suspend fun flushPendingDeviceSettings() = awaitCancellation()
        }

        teardown(settings, flushTimeoutMs = 5_000).switchProfile { left = true }

        assertEquals(true, left)
        assertEquals(5_000, currentTime)
    }

    private fun teardown(
        settings: PlayerSettingsStore,
        onClear: (String) -> Unit = {},
        flushTimeoutMs: Long = 5_000,
        tokens: TokenManagerImpl = TokenManagerImpl(),
        profiles: ProfileRepository = ProfileRepository(ProfileApi(http, ApiV2Gate.Unrestricted), tokens),
    ) = ProfileSwitchTeardown(
        profileRepository = profiles,
        playerSettingsStore = settings,
        overlayPrefsStore = recordingClear("overlays", onClear),
        activeProfileStore = ActiveProfileStore(profiles),
        cardPresentationStore = recordingClear("cards", onClear),
        seekIntervalStore = recordingClear<SeekIntervalStore>("seek", onClear),
        titleArtStore = recordingClear<TitleArtStore>("titleArt", onClear),
        episodeSpoilerStore = recordingClear<EpisodeSpoilerStore>("spoilers", onClear),
        flushTimeoutMs = flushTimeoutMs,
    )

    /** A store that reports its `clear()` and otherwise answers nothing. */
    private inline fun <reified T> recordingClear(name: String, crossinline onClear: (String) -> Unit): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            if (method.name == "clear") onClear(name)
            if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else Unit
        } as T

    /** Collaborators the switch doesn't depend on: they answer nothing and emit nothing. */
    private inline fun <reified T> idle(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else Unit
        } as T
}
