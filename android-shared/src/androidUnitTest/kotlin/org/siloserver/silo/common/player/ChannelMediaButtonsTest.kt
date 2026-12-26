package org.siloserver.silo.common.player

import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import org.siloserver.silo.common.di.playerInfraModule
import org.siloserver.silo.common.di.playerModule
import org.siloserver.silo.common.livetv.LiveMediaButtons
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.di.sharedModules
import org.siloserver.silo.model.settings.SeekIntervalState
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Remote buttons that reach the playback session directly, skipping the window. The session is the one the service
 * builds: it keeps only the last callback it was given, so a second one would silently end part of this.
 */
@RunWith(RobolectricTestRunner::class)
class ChannelMediaButtonsTest {
    private val service = Robolectric.buildService(SiloPlaybackService::class.java)
    private val session by lazy { checkNotNull(service.get().onGetSession(caller("android"))) }
    private val heard = mutableListOf<Int>()

    @Before
    fun setUp() {
        startKoin {
            androidContext(ApplicationProvider.getApplicationContext())
            modules(
                sharedModules() + playerModule + playerInfraModule + module {
                    single { SubtitleManager() }
                    single<PlaybackNetworkEvidenceProvider> { PlaybackNetworkEvidenceProvider.None }
                    single { settings<PlayerSettingsStore>(emptyFlow<Nothing>()) }
                    single { settings<SeekIntervalStore>(MutableStateFlow(SeekIntervalState())) }
                },
            )
        }
        service.create()
        session.player.playWhenReady = true
        DisplayModeSwitchGuard.setSoloPlaybackActive(true)
    }

    @After
    fun tearDown() {
        LiveMediaButtons.scheduled.dispatch = null
        DisplayModeSwitchGuard.setSoloPlaybackActive(false)
        service.destroy()
        stopKoin()
    }

    @Test
    fun aScheduledChannelHearsEveryButtonButTheDisplaysPause() {
        LiveMediaButtons.scheduled.dispatch = { heard += it.keyCode; true }
        DisplayModeSwitchGuard.markSwitched()

        press(KeyEvent.KEYCODE_MEDIA_PAUSE)
        assertEquals(emptyList(), heard)

        press(KeyEvent.KEYCODE_MEDIA_PAUSE, device = 3)
        press(KeyEvent.KEYCODE_MEDIA_PAUSE, from = "com.android.bluetooth")
        press(KeyEvent.KEYCODE_MEDIA_STOP)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP), heard)
    }

    @Test
    fun aLibraryFilmLeavesItsButtonsToMedia3() = assertFalse(
        ModeSwitchMediaButtonCallback.onMediaButtonEvent(session, caller("android"), button(KeyEvent.KEYCODE_MEDIA_PAUSE)),
    )

    /** As the system hands a button to the session. Media3 keeps that way in to itself. */
    private fun press(key: Int, device: Int = KeyCharacterMap.VIRTUAL_KEYBOARD, from: String = "android") {
        ReflectionHelpers.callInstanceMethod<Boolean>(
            ReflectionHelpers.callInstanceMethod<Any>(session, "getImpl"), "onMediaButtonEvent",
            from(MediaSession.ControllerInfo::class.java, caller(from)), from(Intent::class.java, button(key, device)),
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun button(key: Int, device: Int = KeyCharacterMap.VIRTUAL_KEYBOARD) = Intent(Intent.ACTION_MEDIA_BUTTON)
        .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, key, 0, 0, device, 0))

    private fun caller(name: String) =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(name, 1, 1, 1, 1, true, Bundle.EMPTY, true)

    /** Settings nobody changes: each of them is [flow]. */
    private inline fun <reified T> settings(flow: Flow<*>): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, _, _ -> flow } as T
}
