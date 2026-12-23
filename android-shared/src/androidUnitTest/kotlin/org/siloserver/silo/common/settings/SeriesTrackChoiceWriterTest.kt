package org.siloserver.silo.common.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.playback.SeriesSubtitleChoice
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SeriesTrackChoiceWriterTest {

    private val profileA = AuthScopeSnapshot("server", "profile-a", "https://one.example", "token-a")
    private val profileB = AuthScopeSnapshot("server", "profile-b", "https://one.example", "token-b")

    private data class Call(val verb: String, val key: String, val choice: SeriesSubtitleChoice?, val owner: AuthScopeSnapshot)

    private class Recorder {
        val calls = mutableListOf<Call>()
        val results = ArrayDeque<ApiResult<Unit>>()
        fun next(): ApiResult<Unit> = results.removeFirstOrNull() ?: ApiResult.Success(Unit)
    }

    private fun kotlinx.coroutines.test.TestScope.writer(
        recorder: Recorder,
        owner: () -> AuthScopeSnapshot?,
    ) = DefaultSeriesTrackChoiceWriter(
        putSubtitle = { key, choice, o -> recorder.calls += Call("PUT", key, choice, o); recorder.next() },
        deleteSubtitle = { key, o -> recorder.calls += Call("DELETE", key, null, o); recorder.next() },
        captureOwner = { owner() },
        scope = this,
    )

    @Test
    fun `a pick waiting to retry outranks the server's older choice when the item is reopened`() = runTest {
        // The server still answers with the previous choice (English); the
        // viewer's Spanish pick failed and waits for its retry.
        val recorder = Recorder().apply {
            repeat(10) { results += ApiResult.NetworkError(IllegalStateException("offline")) }
        }
        val writer = writer(recorder) { profileA }
        val spanish = SeriesSubtitleChoice.of(
            org.siloserver.silo.model.playback.PlayerSubtitleInfo(
                index = 1, language = "es", codec = "subrip", label = "Spanish SRT", source = "embedded", url = "/s/1.vtt",
            ),
        )
        writer.saveSubtitle("series-1", spanish)
        runCurrent()

        val stale = org.siloserver.silo.model.catalog.WatchDetail(
            contentId = "episode-2", type = "episode", title = "E2", seriesId = "series-1",
            effectiveSubtitleLanguage = "en", effectiveSubtitleMode = "always",
            effectiveSubtitleTrackSignature = org.siloserver.silo.model.playback.SubtitleTrackSignature(language = "en"),
        )
        val reconciled = writer.reconcile(stale)

        assertEquals("es", reconciled.effectiveSubtitleLanguage)
        assertEquals("always", reconciled.effectiveSubtitleMode)
        assertEquals(spanish.trackSignature, reconciled.effectiveSubtitleTrackSignature)
        // Another series is untouched.
        assertEquals(stale.copy(seriesId = "series-2"), writer.reconcile(stale.copy(seriesId = "series-2")))
    }

    @Test
    fun `a pick that lands while the start reads again is not lost`() = runTest {
        val recorder = Recorder()
        val writer = writer(recorder) { profileA }
        val stale = org.siloserver.silo.model.catalog.WatchDetail(
            contentId = "episode-2", type = "episode", title = "E2", seriesId = "series-1",
            effectiveSubtitleLanguage = "en", effectiveSubtitleMode = "always",
        )
        val landedBefore = writer.landedWrites
        writer.saveSubtitle("series-1", SeriesSubtitleChoice.Off)
        advanceUntilIdle()
        // A newer pick fails, fails again in the start's own flush, then lands
        // after the server answered the second read.
        repeat(2) { recorder.results += ApiResult.NetworkError(IllegalStateException("offline")) }
        val spanish = SeriesSubtitleChoice.of(
            org.siloserver.silo.model.playback.PlayerSubtitleInfo(
                index = 1, language = "es", codec = "subrip", label = "Spanish SRT", source = "embedded", url = "/s/1.vtt",
            ),
        )
        writer.saveSubtitle("series-1", spanish)
        runCurrent()
        var reads = 0
        val reconciled = writer.reconcileStart(landedBefore, stale) {
            reads++
            if (reads == 1) {
                val beforeSpanish = stale.copy(effectiveSubtitleMode = "off")
                writer.flushNow()
                beforeSpanish
            } else {
                stale.copy(effectiveSubtitleLanguage = "es")
            }
        }

        assertEquals(null, writer.pendingSubtitle("series-1"), "the newer pick landed")
        assertEquals("es", reconciled.effectiveSubtitleLanguage)
        assertEquals("always", reconciled.effectiveSubtitleMode)
    }

    @Test
    fun `two quick picks land in the order they were made`() = runTest {
        val recorder = Recorder()
        var slowOwnerLookups = 1
        val writer = DefaultSeriesTrackChoiceWriter(
            putSubtitle = { key, choice, o -> recorder.calls += Call("PUT", key, choice, o); recorder.next() },
            deleteSubtitle = { key, o -> recorder.calls += Call("DELETE", key, null, o); recorder.next() },
            // The first pick's owner lookup is slow, so it resumes after the second.
            captureOwner = {
                if (slowOwnerLookups-- > 0) kotlinx.coroutines.delay(100)
                profileA
            },
            scope = this,
        )
        val english = SeriesSubtitleChoice(subtitleLanguage = "en", subtitleTrackIndex = 2, subtitleMode = "always")

        launch { writer.saveSubtitle("series-1", SeriesSubtitleChoice.Off) }
        launch { writer.saveSubtitle("series-1", english) }
        advanceUntilIdle()

        assertEquals(listOf(english), recorder.calls.map { it.choice })
        assertEquals(null, writer.pendingSubtitle("series-1"))
    }

    @Test
    fun `a rotated profile token sends with the new one, and another profile waits`() = runTest {
        var active: AuthScopeSnapshot = profileA
        val recorder = Recorder()
        // A channel the test closes, so the writer's collector ends with it.
        val signals = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val writer = DefaultSeriesTrackChoiceWriter(
            putSubtitle = { key, choice, o -> recorder.calls += Call("PUT", key, choice, o); recorder.next() },
            deleteSubtitle = { key, o -> recorder.calls += Call("DELETE", key, null, o); recorder.next() },
            captureOwner = { active },
            scope = this,
            resumeSignals = signals.receiveAsFlow(),
        )
        val unlocked = profileA.copy(profileToken = "token-a2")

        writer.saveSubtitle("series-1", SeriesSubtitleChoice.Off, owner = profileA)
        active = unlocked
        advanceUntilIdle()
        assertEquals(listOf(unlocked), recorder.calls.map { it.owner })

        writer.saveSubtitle("series-2", SeriesSubtitleChoice.Off, owner = unlocked)
        active = profileB
        advanceUntilIdle()
        assertEquals(1, recorder.calls.size, "nothing goes out under profile B")

        active = unlocked
        signals.send(Unit)
        advanceUntilIdle()
        assertEquals(listOf("series-1", "series-2"), recorder.calls.map { it.key })
        signals.close()
    }

    @Test
    fun `a pick out of automatic retries is sent again when the server is back`() = runTest {
        val recorder = Recorder().apply { repeat(6) { results += ApiResult.NetworkError(IllegalStateException("offline")) } }
        // A channel the test closes, so the writer's collector ends with it.
        val signals = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val writer = DefaultSeriesTrackChoiceWriter(
            putSubtitle = { key, choice, o -> recorder.calls += Call("PUT", key, choice, o); recorder.next() },
            deleteSubtitle = { key, o -> recorder.calls += Call("DELETE", key, null, o); recorder.next() },
            captureOwner = { profileA },
            scope = this,
            now = { testScheduler.currentTime },
            resumeSignals = signals.receiveAsFlow(),
        )
        writer.saveSubtitle("series-1", SeriesSubtitleChoice.Off)
        advanceUntilIdle()
        assertEquals(6, recorder.calls.size, "the first try and five retries failed")

        signals.send(Unit)
        advanceUntilIdle()

        assertEquals(7, recorder.calls.size)
        assertEquals(null, writer.pendingSubtitle("series-1"))
        signals.close()
    }

    private data class AudioCall(val verb: String, val key: String, val choice: org.siloserver.silo.model.playback.SeriesAudioChoice?)

    private fun kotlinx.coroutines.test.TestScope.audioWriter(
        subtitles: Recorder,
        audio: MutableList<AudioCall>,
        audioResults: ArrayDeque<ApiResult<Unit>> = ArrayDeque(),
        owner: () -> AuthScopeSnapshot?,
    ) = DefaultSeriesTrackChoiceWriter(
        putSubtitle = { key, choice, o -> subtitles.calls += Call("PUT", key, choice, o); subtitles.next() },
        deleteSubtitle = { key, o -> subtitles.calls += Call("DELETE", key, null, o); subtitles.next() },
        putAudio = { key, choice, _ -> audio += AudioCall("PUT", key, choice); audioResults.removeFirstOrNull() ?: ApiResult.Success(Unit) },
        deleteAudio = { key, _ -> audio += AudioCall("DELETE", key, null); audioResults.removeFirstOrNull() ?: ApiResult.Success(Unit) },
        captureOwner = { owner() },
        scope = this,
        now = { testScheduler.currentTime },
    )

    private val japanese = org.siloserver.silo.model.catalog.AudioTrack(language = "jpn", codec = "aac", channels = 2)

    @Test
    fun `a pick made under another profile or server is not saved`() = runTest {
        // A download playing for profile B while profile A is active.
        val audio = mutableListOf<AudioCall>()
        val subtitles = Recorder()
        val writer = audioWriter(subtitles, audio) { profileA }

        writer.saveAudio("series-1", org.siloserver.silo.model.playback.SeriesAudioChoice.of(japanese, 1), owner = profileB)
        writer.saveSubtitle("series-1", SeriesSubtitleChoice.Off, owner = profileA.copy(serverId = "other"))
        writer.saveSubtitle("series-2", SeriesSubtitleChoice.Off, owner = profileA.copy(serverUrl = "https://remote.example"))
        advanceUntilIdle()

        assertTrue(audio.isEmpty())
        assertEquals(listOf("series-2"), subtitles.calls.map { it.key }, "only the playback owned by the active profile saves")
    }

    @Test
    fun `a pick that never landed expires instead of overwriting a newer choice later`() = runTest {
        val audio = mutableListOf<AudioCall>()
        val results = ArrayDeque<ApiResult<Unit>>().apply { repeat(20) { add(ApiResult.NetworkError(IllegalStateException("offline"))) } }
        val writer = audioWriter(Recorder(), audio, results) { profileA }
        writer.saveAudio("series-1", org.siloserver.silo.model.playback.SeriesAudioChoice.of(japanese, 1))
        advanceUntilIdle()
        val attempts = audio.size
        assertTrue(writer.pendingAudio("series-1") != null, "still waiting after the automatic retries")

        // Long after, another device has chosen differently; reopening an
        // item flushes the queue, and the stale pick must not go out.
        testScheduler.advanceTimeBy(11 * 60_000L)
        results.clear()
        writer.flushNow()

        assertEquals(attempts, audio.size)
        assertEquals(null, writer.pendingAudio("series-1"))
        assertTrue(writer.pendingSeries("profile-a").isEmpty())
    }

    @Test
    fun `a sign-out drops queued picks, a profile switch keeps them`() = runTest {
        val transitions = kotlinx.coroutines.channels.Channel<org.siloserver.silo.network.IdentityTransition>(
            kotlinx.coroutines.channels.Channel.UNLIMITED,
        )
        val recorder = Recorder().apply { repeat(20) { results += ApiResult.NetworkError(IllegalStateException("offline")) } }
        val writer = DefaultSeriesTrackChoiceWriter(
            putSubtitle = { key, choice, o -> recorder.calls += Call("PUT", key, choice, o); recorder.next() },
            deleteSubtitle = { key, o -> recorder.calls += Call("DELETE", key, null, o); recorder.next() },
            captureOwner = { profileA },
            scope = this,
            identityChanges = transitions.receiveAsFlow(),
        )
        fun willChange(kind: org.siloserver.silo.network.IdentityTransitionKind) =
            org.siloserver.silo.network.IdentityTransition(
                phase = org.siloserver.silo.network.IdentityTransitionPhase.WILL_CHANGE,
                kind = kind,
                generation = 1,
                targetServerId = profileA.serverId,
            )
        writer.saveSubtitle("series-1", SeriesSubtitleChoice.Off)
        runCurrent()

        transitions.send(willChange(org.siloserver.silo.network.IdentityTransitionKind.PROFILE_SWITCH))
        runCurrent()
        assertTrue(writer.pendingSubtitle("series-1") != null, "a profile switch keeps the pick")

        transitions.send(willChange(org.siloserver.silo.network.IdentityTransitionKind.SIGN_OUT))
        runCurrent()
        assertEquals(null, writer.pendingSubtitle("series-1"))
        val attempts = recorder.calls.size
        advanceUntilIdle()
        assertEquals(attempts, recorder.calls.size, "nothing is sent for the ended login")
        transitions.close()
    }

    @Test
    fun `picks already taken by a drain are not sent after their login ends`() = runTest {
        val transitions = kotlinx.coroutines.channels.Channel<org.siloserver.silo.network.IdentityTransition>(
            kotlinx.coroutines.channels.Channel.UNLIMITED,
        )
        val firstRequest = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val writer = DefaultSeriesTrackChoiceWriter(
            putSubtitle = { key, _, _ ->
                sent += key
                if (key == "series-1") firstRequest.await()
                ApiResult.Success(Unit)
            },
            deleteSubtitle = { key, _ -> sent += key; ApiResult.Success(Unit) },
            // The same server and profile throughout: a new login looks alike.
            captureOwner = { profileA },
            scope = this,
            identityChanges = transitions.receiveAsFlow(),
        )
        writer.saveSubtitle("series-1", SeriesSubtitleChoice.Off)
        writer.saveSubtitle("series-2", SeriesSubtitleChoice.Off)
        runCurrent()
        assertEquals(listOf("series-1"), sent, "the first request is on the wire, the second waits in the batch")

        transitions.send(
            org.siloserver.silo.network.IdentityTransition(
                phase = org.siloserver.silo.network.IdentityTransitionPhase.WILL_CHANGE,
                kind = org.siloserver.silo.network.IdentityTransitionKind.SIGN_OUT,
                generation = 1,
                targetServerId = profileA.serverId,
            ),
        )
        runCurrent()
        firstRequest.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("series-1"), sent, "the rest of the batch belonged to the ended login")
        assertEquals(null, writer.pendingSubtitle("series-2"))
        transitions.close()
    }
}
