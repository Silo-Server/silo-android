package org.siloserver.silo.common.settings

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.playback.SeriesAudioChoice
import org.siloserver.silo.model.playback.SeriesSubtitleChoice
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.TrackPreferenceRead

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineTrackChoicesTest {
    private val spanish = SeriesAudioChoice(audioTrackIndex = 1, audioLanguage = "es")
    private val japanese = SeriesAudioChoice(audioTrackIndex = 0, audioLanguage = "ja")

    private fun owner(profile: String = "main", account: String? = "account") =
        AuthScopeSnapshot(
            serverId = "server", profileId = profile, serverUrl = "https://server.invalid", profileToken = null, accountId = account,
        )

    /** A server with one series. */
    private inner class FakeServer : OfflineTrackChoices.Api {
        var online = true
        var clock = 0L
        val audio = HashMap<String, Pair<SeriesAudioChoice, Long>>()

        /** Runs once, after the next audio read has its answer and before the caller gets it. */
        var duringRead: (suspend () -> Unit)? = null

        private fun <T> answer(value: () -> T): ApiResult<T> =
            if (online) ApiResult.Success(value()) else ApiResult.NetworkError(Exception("offline"))

        override suspend fun subtitle(seriesKey: String, owner: AuthScopeSnapshot) =
            answer { TrackPreferenceRead<SeriesSubtitleChoice>(null, null, clock) }

        override suspend fun audio(seriesKey: String, owner: AuthScopeSnapshot) = answer {
            val row = audio["${owner.profileId}/$seriesKey"]
            TrackPreferenceRead(row?.first, row?.second?.let { Instant.ofEpochMilli(it).toString() }, clock)
        }.also { duringRead.also { duringRead = null }?.invoke() }

        override suspend fun saveSubtitle(seriesKey: String, choice: SeriesSubtitleChoice, owner: AuthScopeSnapshot) = answer { }

        override suspend fun saveAudio(seriesKey: String, choice: SeriesAudioChoice, owner: AuthScopeSnapshot) = answer {
            audio["${owner.profileId}/$seriesKey"] = choice to clock
        }
    }

    private class MemoryStore : OfflineTrackChoiceStore {
        val values = LinkedHashMap<Pair<String, OfflineTrackChoiceKey>, String>()
        override fun read(kind: String, key: OfflineTrackChoiceKey) = values[kind to key]
        override fun write(kind: String, key: OfflineTrackChoiceKey, value: String) { values[kind to key] = value }
        override fun keys(kind: String, accountId: String) =
            values.keys.filter { it.first == kind && it.second.accountId == accountId }.map { it.second }
    }

    private val server = FakeServer()
    private val store = MemoryStore()
    private val online = MutableSharedFlow<Unit>()
    private var active = owner()

    /** How far this device's clock is ahead of the server's. */
    private var clockLead = 0L

    private fun TestScope.choices(streaming: SeriesTrackChoiceWriter? = null) = OfflineTrackChoices(
        api = server,
        store = store,
        captureOwner = { active },
        scope = TestScopeOf(this),
        streamingChoices = { streaming },
        resumeSignals = online,
        now = { server.clock + clockLead },
    )

    @Suppress("FunctionName")
    private fun TestScopeOf(test: TestScope) =
        kotlinx.coroutines.CoroutineScope(test.backgroundScope.coroutineContext + UnconfinedTestDispatcher(test.testScheduler))

    @Test
    fun aNewerChoiceMadeElsewhereWinsEvenIfThisClockIsFast() = runTest {
        clockLead = 3_600_000
        val choices = choices()
        choices.refresh(owner(), "show")
        server.online = false
        server.clock = 5_000
        choices.pick(owner(), "show", spanish)

        // Another device chose later than this one did.
        server.online = true
        server.audio["main/show"] = japanese to 7_000
        server.clock = 9_000
        online.emit(Unit)
        assertEquals(japanese, server.audio["main/show"]?.first)
        assertEquals(japanese, choices.choices(owner(), "show").audio)
    }

    @Test
    fun aPickWaitsForItsOwnProfileAndAccount() = runTest {
        val choices = choices()
        server.online = false
        choices.pick(owner(), "show", spanish)

        server.online = true
        for (other in listOf(owner("kids"), owner(account = "another"), owner(account = null))) {
            active = other
            online.emit(Unit)
            assertEquals(0, server.audio.size)
        }
        active = owner()
        online.emit(Unit)
        assertEquals(spanish, server.audio["main/show"]?.first)
    }

    @Test
    fun anUnsentStreamingPickDoesNotReplaceALaterOneInADownload() = runTest {
        val streaming = DefaultSeriesTrackChoiceWriter(
            putSubtitle = { _, _, _ -> ApiResult.Success(Unit) },
            deleteSubtitle = { _, _ -> ApiResult.Success(Unit) },
            putAudio = server::saveAudio,
            captureOwner = { active },
            scope = TestScopeOf(this),
        )
        val choices = choices(streaming)
        server.online = false
        streaming.saveAudio("show", japanese, owner())
        choices.pick(owner(), "show", spanish)

        server.online = true
        online.emit(Unit)
        streaming.flushNow()
        assertEquals(spanish, server.audio["main/show"]?.first)
    }

    @Test
    fun aStreamingPickThatLandsWhileAnOlderDownloadPickIsBeingSentStays() = runTest {
        val choices = choices()
        server.online = false
        choices.pick(owner(), "show", spanish)

        server.online = true
        server.duringRead = {
            server.saveAudio("show", japanese, owner())
            choices.landedAudio(owner(), "show", japanese)
        }
        online.emit(Unit)
        assertEquals(japanese, server.audio["main/show"]?.first)
        assertEquals(japanese, choices.choices(owner(), "show").audio)
    }
}
