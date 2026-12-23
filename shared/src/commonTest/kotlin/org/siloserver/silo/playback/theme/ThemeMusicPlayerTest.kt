package org.siloserver.silo.playback.theme

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.catalog.ThemeSelection
import org.siloserver.silo.model.catalog.ThemeTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ThemeMusicPlayerTest {

    private class FakeAudio(var loop: Boolean) : ThemeAudio {
        override var volume: Float = 1f
        var listener: ThemeAudio.Listener? = null
        var released = false
        override fun setLooping(loop: Boolean) { this.loop = loop }
        override fun play() = Unit
        override fun pause() = Unit
        override fun release() { released = true }
        fun started() = listener!!.onPlaying()
        fun ended() = listener!!.onEnded()
    }

    private class Harness(scope: TestScope) {
        val grants = mutableListOf<Pair<String, String>>()
        val audios = mutableListOf<FakeAudio>()
        var converted = false
        var gate: CompletableDeferred<Unit>? = null
        val player = ThemeMusicPlayer(
            scope = scope.backgroundScope,
            grant = { owner, theme ->
                grants += owner to theme
                gate?.await()
                ThemeGrant("https://server/$owner/$theme?token=${grants.size}", converted)
            },
            createAudio = { _, loop, listener ->
                FakeAudio(loop).also { it.listener = listener; audios += it }
            },
        )
        val audio get() = audios.last()
    }

    private fun selection(owner: String, vararg themes: String) =
        ThemeSelection(owner, themes.map { ThemeTrack(id = it) })

    @Test
    fun aConvertedLoopThatNeverPlaysCannotReplayForever() = runTest {
        val h = Harness(this)
        h.converted = true
        h.player.select(selection("movie:1", "7"), loop = true)
        runCurrent()
        h.audio.ended()
        runCurrent()
        h.audio.ended()
        runCurrent()
        assertEquals(2, h.grants.size)
    }

    @Test
    fun anImmediateStopAlsoReleasesAThemeStillFadingOut() = runTest {
        val h = Harness(this)
        h.player.select(selection("movie:1", "7"), loop = false)
        runCurrent()
        h.audio.started()
        settle()
        h.player.stop() // fading out
        runCurrent()
        assertFalse(h.audio.released)
        h.player.stop(immediate = true) // playback starts during the fade
        runCurrent()
        assertTrue(h.audio.released)
        assertFalse(h.player.isAudible)
    }

    @Test
    fun aGrantThatLandsAfterStopIsDropped() = runTest {
        val h = Harness(this)
        h.gate = CompletableDeferred()
        h.player.select(selection("movie:1", "7"), loop = false)
        runCurrent()
        h.player.stop()
        h.gate!!.complete(Unit)
        settle()
        assertTrue(h.audios.isEmpty())
    }

    @Test
    fun grantsNeverAppearInToString() {
        assertFalse("secret" in ThemeGrant("https://x/?token=secret", converted = false).toString())
    }
}

/** Runs every fade, grant and grace delay, including the player's background work. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.settle() {
    advanceTimeBy(10_000)
    runCurrent()
}
