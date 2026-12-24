package org.siloserver.silo.common.settings

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import org.siloserver.silo.common.diagnostics.SiloLog
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.playback.OfflineTrackChoice
import org.siloserver.silo.model.playback.SavedTrackChoice
import org.siloserver.silo.model.playback.SeriesAudioChoice
import org.siloserver.silo.model.playback.SeriesSubtitleChoice
import org.siloserver.silo.model.playback.replaces
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.TrackPreferenceRead

/**
 * The audio and subtitle choices downloads play with. A series' choice is kept
 * on this device, so a download starts with it and passes a pick on to the
 * next episode with no connection. A pick reaches the server when it can be
 * reached again, unless a newer choice was made elsewhere meanwhile
 * ([replaces]).
 *
 * Streaming picks go through [SeriesTrackChoiceWriter], which reports the ones
 * that land here ([landed]).
 */
class OfflineTrackChoices(
    private val api: Api,
    private val store: OfflineTrackChoiceStore,
    private val captureOwner: suspend () -> AuthScopeSnapshot?,
    private val scope: CoroutineScope,
    /** Holds the picks made while streaming, which a later pick in a download replaces. */
    private val streamingChoices: () -> SeriesTrackChoiceWriter? = { null },
    /** Whether the key's profile has a download the choice applies to. */
    private val hasDownload: suspend (OfflineTrackChoiceKey) -> Boolean = { false },
    /** Moments worth sending what waits: the server reachable, the app foregrounded. */
    resumeSignals: Flow<Unit> = emptyFlow(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** The server's side of a series' choices. */
    interface Api {
        suspend fun subtitle(seriesKey: String, owner: AuthScopeSnapshot): ApiResult<TrackPreferenceRead<SeriesSubtitleChoice>>
        suspend fun audio(seriesKey: String, owner: AuthScopeSnapshot): ApiResult<TrackPreferenceRead<SeriesAudioChoice>>
        suspend fun saveSubtitle(seriesKey: String, choice: SeriesSubtitleChoice, owner: AuthScopeSnapshot): ApiResult<Unit>
        suspend fun saveAudio(seriesKey: String, choice: SeriesAudioChoice, owner: AuthScopeSnapshot): ApiResult<Unit>
    }

    data class Choices(val subtitle: SeriesSubtitleChoice?, val audio: SeriesAudioChoice?)

    /** One kind of choice: how it is kept, read and saved. */
    private class Kind<T>(
        val name: String,
        val serializer: KSerializer<T>,
        val read: suspend (String, AuthScopeSnapshot) -> ApiResult<TrackPreferenceRead<T>>,
        val save: suspend (String, T, AuthScopeSnapshot) -> ApiResult<Unit>,
        /** Takes back a streaming pick that has not been sent. */
        val withdrawStreaming: (AuthScopeSnapshot, String) -> Unit,
        /** Whether a streaming pick has not been sent yet, or is on its way. */
        val streamingWaits: suspend (String) -> Boolean,
    )

    private val subtitle = Kind(
        "subtitle", SeriesSubtitleChoice.serializer(), api::subtitle, api::saveSubtitle,
        withdrawStreaming = { owner, key -> streamingChoices()?.withdrawSubtitle(owner, key) },
        streamingWaits = { key -> streamingChoices()?.pendingSubtitle(key) != null },
    )
    private val audio = Kind(
        "audio", SeriesAudioChoice.serializer(), api::audio, api::saveAudio,
        withdrawStreaming = { owner, key -> streamingChoices()?.withdrawAudio(owner, key) },
        streamingWaits = { key -> streamingChoices()?.pendingAudio(key) != null },
    )

    /** Guards each read-change-write of [store]; never held across a request. */
    private val stored = Any()
    private val sending = Mutex()

    init {
        scope.launch { resumeSignals.collect { send() } }
    }

    /**
     * What [owner]'s download of [seriesKey] starts with. Asks the server
     * first, for [READ_LIMIT_MS] at most: with no answer it is what this
     * device last knew.
     */
    suspend fun choices(owner: AuthScopeSnapshot, seriesKey: String): Choices {
        withTimeoutOrNull(READ_LIMIT_MS) { refresh(owner, seriesKey) }
        val key = owner.key(seriesKey) ?: return Choices(null, null)
        return synchronized(stored) {
            Choices(
                subtitle = store.load(subtitle.name, key, subtitle.serializer).current,
                audio = store.load(audio.name, key, audio.serializer).current,
            )
        }
    }

    /** Reads the server's choices for [seriesKey], so they are known with no connection. */
    suspend fun refresh(owner: AuthScopeSnapshot, seriesKey: String) {
        coroutineScope {
            launch { refresh(subtitle, owner, seriesKey) }
            launch { refresh(audio, owner, seriesKey) }
        }
    }

    private suspend fun <T> refresh(kind: Kind<T>, owner: AuthScopeSnapshot, seriesKey: String) {
        val key = owner.key(seriesKey) ?: return
        val before = synchronized(stored) { store.load(kind.name, key, kind.serializer) }
        val row = (kind.read(seriesKey, owner) as? ApiResult.Success)?.data?.saved() ?: return
        // Something newer was stored while the read was out: its answer is old.
        change(kind, key) { if (it.seen == before.seen) it.copy(seen = row) else it }
    }

    /** Remembers a subtitle picked in a download and sends it once the server can be reached. */
    fun pick(owner: AuthScopeSnapshot, seriesKey: String, choice: SeriesSubtitleChoice) = pick(subtitle, owner, seriesKey, choice)

    /** [pick] for the audio track. */
    fun pick(owner: AuthScopeSnapshot, seriesKey: String, choice: SeriesAudioChoice) = pick(audio, owner, seriesKey, choice)

    private fun <T> pick(kind: Kind<T>, owner: AuthScopeSnapshot, seriesKey: String, choice: T) {
        val key = owner.key(seriesKey) ?: return
        kind.withdrawStreaming(owner, seriesKey)
        change(kind, key) { it.picked(choice, now()) }
        scope.launch { send() }
    }

    /**
     * A streaming pick reached the server: [choice], or null for back to
     * automatic. Kept only for a series with a download, or one already known
     * here. It is later than any pick still waiting here, because a pick here
     * takes back the streaming one that had not been sent.
     */
    suspend fun landed(owner: AuthScopeSnapshot, seriesKey: String, choice: SeriesSubtitleChoice?) = landed(subtitle, owner, seriesKey, choice)

    suspend fun landedAudio(owner: AuthScopeSnapshot, seriesKey: String, choice: SeriesAudioChoice?) = landed(audio, owner, seriesKey, choice)

    private suspend fun <T> landed(kind: Kind<T>, owner: AuthScopeSnapshot, seriesKey: String, choice: T?) {
        val key = owner.key(seriesKey) ?: return
        val known = store.read(kind.name, key)
        if (known == null && !hasDownload(key)) return
        synchronized(stored) {
            // Written while the downloads were read: a later pick in one of them.
            if (store.read(kind.name, key) != known) return
            store.save(kind.name, key, kind.serializer, OfflineTrackChoice(seen = SavedTrackChoice(choice)))
        }
    }

    /** Sends the active profile's waiting picks. Another profile's wait for it. */
    private suspend fun send() {
        sending.withLock {
            val owner = captureOwner() ?: return
            send(subtitle, owner)
            send(audio, owner)
        }
    }

    private suspend fun <T> send(kind: Kind<T>, owner: AuthScopeSnapshot) {
        val waiting = synchronized(stored) {
            store.keys(kind.name, owner.accountId ?: return)
                .filter { it == owner.key(it.seriesKey) }
                .mapNotNull { key -> store.load(kind.name, key, kind.serializer).pick?.let { key to it } }
        }
        for ((key, pick) in waiting) {
            val read = when (val result = attempt { kind.read(key.seriesKey, owner) }) {
                is ApiResult.Success -> result.data
                // Refused for this series: the ones behind it may still go.
                is ApiResult.Error -> if (result.isTransient()) return else continue
                is ApiResult.NetworkError -> return
            }
            val row = read.saved()
            if (!pick.replaces(row, read.serverTimeMs, readAtMs = now())) {
                SiloLog.i(CATEGORY, TAG, "${kind.name} pick dropped: a newer choice was made elsewhere")
                change(kind, key) {
                    when (it.pick) {
                        pick -> OfflineTrackChoice(seen = row)
                        // Gone: a streaming pick landed during the read, and what it stored is newer.
                        null -> it
                        else -> it.copy(seen = row)
                    }
                }
                continue
            }
            // A streaming pick made since this one is later: one still on its way
            // goes first, and one that landed during the read took this one's place.
            if (kind.streamingWaits(key.seriesKey)) continue
            if (synchronized(stored) { store.load(kind.name, key, kind.serializer).pick } != pick) continue
            when (val result = attempt { kind.save(key.seriesKey, pick.choice, owner) }) {
                is ApiResult.Success -> {
                    // Read back for the row's time: a pick made meanwhile must
                    // not take this device's own write for someone else's.
                    val saved = (attempt { kind.read(key.seriesKey, owner) } as? ApiResult.Success)?.data?.saved()
                        ?: SavedTrackChoice(pick.choice)
                    change(kind, key) {
                        // Gone, as above.
                        val waitingPick = it.pick ?: return@change it
                        val newer = waitingPick.takeIf { waitingPick != pick }
                        OfflineTrackChoice(seen = saved, pick = newer?.copy(overUpdatedAtMs = saved.updatedAtMs))
                    }
                }
                is ApiResult.Error -> if (result.isTransient()) {
                    return
                } else {
                    SiloLog.w(CATEGORY, TAG, "${kind.name} pick refused (${result.code} ${result.error})")
                    change(kind, key) { if (it.pick == pick) it.copy(seen = row, pick = null) else it }
                }
                is ApiResult.NetworkError -> return
            }
        }
    }

    private suspend fun <R> attempt(request: suspend () -> ApiResult<R>): ApiResult<R> = try {
        request()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.NetworkError(e)
    }

    private fun <T> change(kind: Kind<T>, key: OfflineTrackChoiceKey, edit: (OfflineTrackChoice<T>) -> OfflineTrackChoice<T>) {
        synchronized(stored) {
            store.save(kind.name, key, kind.serializer, edit(store.load(kind.name, key, kind.serializer)))
        }
    }

    /** Null for a scope with no account of its own (temporary remote playback): nothing is kept for it. */
    private fun AuthScopeSnapshot.key(seriesKey: String): OfflineTrackChoiceKey? {
        val account = accountId?.takeIf { it.isNotBlank() } ?: return null
        val profile = profileId?.takeIf { it.isNotBlank() } ?: return null
        return OfflineTrackChoiceKey(serverId, account, profile, seriesKey).takeIf { seriesKey.isNotBlank() }
    }

    private fun <T> TrackPreferenceRead<T>.saved(): SavedTrackChoice<T> =
        SavedTrackChoice(choice, updatedAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() })

    /** Worth another try later, or an answer about the credentials rather than the pick. */
    private fun ApiResult.Error.isTransient(): Boolean =
        code >= 500 || code in setOf(401, 408, 425, 429) || error == "identity_changed"

    private companion object {
        const val TAG = "OfflineTrackChoices"
        val CATEGORY = DiagnosticsLogCategory.NETWORK

        /** How long opening a download waits for the server's choice, as on Apple. */
        const val READ_LIMIT_MS = 2_000L
    }
}
