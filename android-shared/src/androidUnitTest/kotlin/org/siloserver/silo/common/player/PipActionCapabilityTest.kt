package org.siloserver.silo.common.player

import android.content.Context
import android.content.Intent
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PipActionCapabilityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun missingCapabilityCannotDispatchCustomAction() {
        val customActions = listOf(
            SiloPlaybackService.ACTION_PIP_PLAY,
            SiloPlaybackService.ACTION_PIP_PAUSE,
            SiloPlaybackService.ACTION_PIP_SKIP_BACK,
            SiloPlaybackService.ACTION_PIP_SKIP_FORWARD,
        )

        customActions.forEach { action ->
            val player = RecordingPlayer()
            val intent = Intent(context, SiloPlaybackService::class.java).setAction(action)

            assertFalse(PipActionCapability.isAuthorized(intent))
            assertTrue(SiloPlaybackService.dispatchPictureInPictureAction(intent, player.proxy))
            assertTrue(
                player.calls.isEmpty(),
                "unauthenticated custom action $action must not touch the player",
            )
        }
    }

    @Test
    fun rotationInvalidatesPreviouslyIssuedIntentAndAuthorizesNewIntent() {
        val staleIntent =
            PipActionCapability.intent(context, SiloPlaybackService.ACTION_PIP_PAUSE)

        PipActionCapability.rotate()

        val stalePlayer = RecordingPlayer()
        assertFalse(PipActionCapability.isAuthorized(staleIntent))
        assertTrue(
            SiloPlaybackService.dispatchPictureInPictureAction(staleIntent, stalePlayer.proxy),
        )
        assertTrue(stalePlayer.calls.isEmpty(), "a stale capability must not touch the player")

        val currentPlayer = RecordingPlayer()
        val currentIntent =
            PipActionCapability.intent(context, SiloPlaybackService.ACTION_PIP_PAUSE)
        assertTrue(PipActionCapability.isAuthorized(currentIntent))
        assertTrue(
            SiloPlaybackService.dispatchPictureInPictureAction(currentIntent, currentPlayer.proxy),
        )
        assertEquals(listOf("pause"), currentPlayer.calls)
    }

    private class RecordingPlayer : InvocationHandler {
        val calls = mutableListOf<String>()
        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
            this,
        ) as Player

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            when (method.name) {
                "setPlayWhenReady", "play", "pause", "seekTo" -> calls += method.name
            }
            return when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 60_000L
                Float::class.javaPrimitiveType -> 0f
                Double::class.javaPrimitiveType -> 0.0
                else -> null
            }
        }
    }
}
