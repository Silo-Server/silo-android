package org.siloserver.silo.tv.ui.screens.player

import androidx.media3.common.Player
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The first frame is on screen. The channel's card goes once the picture moves. */
@OptIn(ExperimentalCoroutinesApi::class)
class TvMovingPictureTest {
    private var position = 1_800_000L
    private var playWhenReady = true
    private val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
        when (method.name) {
            "getCurrentPosition" -> position
            "getPlayWhenReady" -> playWhenReady
            else -> error("unexpected ${method.name}")
        }
    } as Player
    private var movedAt: Long? = null

    private fun TestScope.watch() = launch {
        player.awaitMovingPicture()
        movedAt = currentTime
    }

    @Test
    fun aPictureHeldByTheTvKeepsTheCardUntilItMoves() = runTest {
        watch()
        advanceTimeBy(3_000)
        assertNull(movedAt)
        position += 40
        advanceTimeBy(100)
        assertEquals(3_000L, movedAt)
    }

    @Test
    fun aPauseShowsThePictureAtOnce() = runTest {
        watch()
        advanceTimeBy(1_000)
        playWhenReady = false
        advanceTimeBy(100)
        assertEquals(1_000L, movedAt)
    }

    @Test
    fun aPictureThatNeverMovesShowsAfterTenSeconds() = runTest {
        watch()
        advanceTimeBy(20_000)
        assertEquals(10_000L, movedAt)
    }
}
