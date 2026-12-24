package org.siloserver.silo.companion

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.siloserver.silo.model.companion.DialogueLine
import org.siloserver.silo.model.companion.DialogueLines
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapRequest
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.RecapState
import org.siloserver.silo.model.companion.RecappedEpisode
import org.siloserver.silo.model.companion.WatchCompanionRead
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.CompanionAnswer
import org.siloserver.silo.network.apiv2.CompanionReadQuery

/** The sections of the player's reader, in the order they show. */
enum class CompanionSection { Previously, SoFar, JustSaid }

/** What the player's button opens, or that there is no button. */
enum class CompanionOffer { None, JustSaid, CatchUp }

/** The playback the companion is about. Anything known of another one is dropped. */
data class CompanionPlayback(
    val contentId: String,
    val fileId: Int,
    val sessionId: String,
    val isEpisode: Boolean,
    /** The file is one part of a film split across files. */
    val isPart: Boolean,
    /** The file has a subtitle track the server can read as text. */
    val hasTextSubtitles: Boolean,
)

/** What the companion needs from the player. */
interface CompanionPlayer {
    val positionSeconds: Double
    val isPaused: Boolean

    /** The active subtitle track's language, or null with none on. */
    val subtitleLanguage: String?

    /** The playback attempt behind [sessionId], or null once it is no longer live. */
    suspend fun attemptId(sessionId: String): String?

    /** Reports [positionSeconds] now. True once the server has accepted it. */
    suspend fun reportProgress(sessionId: String, positionSeconds: Double): Boolean
}

enum class JustSaidStatus { Preparing, Ready, NoSubtitles, Failed }

data class JustSaidView(
    val status: JustSaidStatus = JustSaidStatus.Preparing,
    /** The playhead the lines end before. */
    val atSeconds: Double = 0.0,
    val lines: List<DialogueLine> = emptyList(),
    /** Set when the lines are not in the viewer's own first choice of language. */
    val fallbackLanguage: String? = null,
)

/** A page of the episodes before the ones Previously on covers. */
data class EarlierView(
    val loading: Boolean = true,
    val failed: Boolean = false,
    val items: List<RecappedEpisode> = emptyList(),
    val hasMore: Boolean = false,
)

data class PlayerCompanionState(
    val offer: CompanionOffer = CompanionOffer.None,
    val sections: List<CompanionSection> = emptyList(),
    val open: Boolean = false,
    val section: CompanionSection = CompanionSection.JustSaid,
    val isEpisode: Boolean = false,
    val isPart: Boolean = false,
    val previously: RecapView = RecapView(),
    /** Last season has something to recap: the closed row shows. */
    val hasLastSeason: Boolean = false,
    val lastSeasonOpen: Boolean = false,
    val lastSeason: RecapView = RecapView(),
    val earlierAvailable: Boolean = false,
    /** Set while the viewer pages through earlier episodes. */
    val earlier: EarlierView? = null,
    val soFar: RecapView = RecapView(),
    val soFarTooEarly: Boolean = false,
    /** The point being written while older text stays readable. */
    val soFarWritingUpTo: Int? = null,
    val justSaid: JustSaidView = JustSaidView(),
)

/** The section a viewer most likely wants, from how the film stood before the panel paused anything. */
fun initialCompanionSection(
    positionSeconds: Double,
    wasPaused: Boolean,
    hasEarlierRecap: Boolean,
): CompanionSection = when {
    positionSeconds < SO_FAR_FLOOR_SECONDS ->
        if (hasEarlierRecap) CompanionSection.Previously else CompanionSection.JustSaid
    wasPaused -> CompanionSection.SoFar
    else -> CompanionSection.JustSaid
}

/** "So far" covers a point at least this far in. */
const val SO_FAR_FLOOR_SECONDS = 120.0

/** The server stores "So far" at multiples of this many seconds. */
const val SO_FAR_STEP_SECONDS = 30

/** A replay starts this long before the line, so its first words are heard whole. */
const val REPLAY_LEAD_SECONDS = 1.0

/** Where playback goes to hear the line at [startSeconds]. */
fun replayPosition(startSeconds: Double): Double = (startSeconds - REPLAY_LEAD_SECONDS).coerceAtLeast(0.0)

/**
 * The Watch Companion in the player, shared by the phone and TV apps.
 *
 * When a playback starts it reads, for free, whether there is anything to
 * offer. It asks for a recap only for the section the viewer has open. Closing
 * the panel, the background and a new playback end every request at once. Text
 * from past the playhead goes as soon as playback moves back before it.
 *
 * Every call comes from the player's main thread.
 */
class PlayerCompanionController(
    private val repository: WatchCompanionRepository,
    private val player: CompanionPlayer,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(PlayerCompanionState())
    val state: StateFlow<PlayerCompanionState> = _state.asStateFlow()

    private var playback: CompanionPlayback? = null
    private var owner: AuthScopeSnapshot? = null
    private var offerJob: Job? = null

    /** The one piece of work an open section has. */
    private var work: Job? = null
    private var retryTimer: Job? = null
    private var background = false

    /** The offer still has to be read, once the player is back on screen. */
    private var offerDue = false

    private val previously = RecapSlot()
    private val lastSeason = RecapSlot()
    private val soFar = RecapSlot(events = true)
    private var hasLastSeason = false
    private var earlierAvailable = false
    private var hasEarlierRecap = false
    private var earlierCursor: String? = null

    /** The cursor of the page of earlier episodes on screen. */
    private var earlierPage: String? = null

    /** The position So far was last read for. */
    private var soFarAt = 0.0

    /**
     * Whether [soFarAt] stays put. Until somebody writes the point, it follows the film. From then
     * on the reads, and a translation, are for the point that was asked for.
     */
    private var soFarSettled = false
    private var readerBusy = false

    /** The playback on screen, or null while there is none. Another one clears everything. */
    fun onPlayback(next: CompanionPlayback?) {
        val previous = playback
        if (next == previous) return
        playback = next
        // The track inventory can fill in while the same playback runs.
        if (next != null && previous != null && next.copy(hasTextSubtitles = previous.hasTextSubtitles) == previous) {
            if (_state.value.offer != CompanionOffer.CatchUp) loadOffer(next)
            return
        }
        reset()
        if (next != null) loadOffer(next)
    }

    private fun reset() {
        offerJob?.cancel()
        offerDue = false
        stopWork()
        owner = null
        listOf(previously, lastSeason, soFar).forEach { it.close(); it.clear() }
        hasLastSeason = false
        earlierAvailable = false
        hasEarlierRecap = false
        earlierCursor = null
        soFarAt = 0.0
        readerBusy = false
        _state.value = PlayerCompanionState()
    }

    private fun loadOffer(playback: CompanionPlayback) {
        offerJob?.cancel()
        offerDue = background
        if (background) return
        offerJob = scope.launch {
            val owner = repository.api.captureOwner() ?: return@launch
            this@PlayerCompanionController.owner = owner
            val capability = repository.capability(owner) ?: return@launch
            // A library can be off while the server is on; only this read knows. It starts nothing.
            val read = if (capability.recaps) firstRead(owner, playback) else null
            if (playback != this@PlayerCompanionController.playback) return@launch
            val recaps = read != null && !read.isOff
            read?.takeIf { recaps }?.let(::receiveEarlier)
            val offer = when {
                recaps -> CompanionOffer.CatchUp
                capability.justSaid && playback.hasTextSubtitles -> CompanionOffer.JustSaid
                else -> CompanionOffer.None
            }
            _state.value = _state.value.copy(
                offer = offer,
                sections = when {
                    offer == CompanionOffer.None -> emptyList()
                    !recaps -> listOf(CompanionSection.JustSaid)
                    playback.isEpisode -> CompanionSection.entries
                    else -> listOf(CompanionSection.SoFar, CompanionSection.JustSaid)
                },
                isEpisode = playback.isEpisode,
                isPart = playback.isPart,
            )
            publish()
        }
    }

    private suspend fun firstRead(owner: AuthScopeSnapshot, playback: CompanionPlayback): WatchCompanionRead? {
        repeat(RecapFollower.MAX_RETRIES + 1) { attempt ->
            val answer = repository.api.read(owner, query(playback))
            (answer.result as? ApiResult.Success)?.let { return it.data }
            if (!answer.isTransient) return null
            delay(RecapFollower.waitMs(answer.retryAfterSeconds, attempt + 1))
        }
        return null
    }

    /** Opens the panel. [positionSeconds] and [wasPaused] are how the film stood before the panel changed anything. */
    fun open(positionSeconds: Double = player.positionSeconds, wasPaused: Boolean = player.isPaused) {
        val current = _state.value
        if (current.open || current.offer == CompanionOffer.None) return
        val section = initialCompanionSection(positionSeconds, wasPaused, hasEarlierRecap)
            .takeIf { it in current.sections } ?: CompanionSection.JustSaid
        readerBusy = false
        _state.value = current.copy(open = true, lastSeasonOpen = false, earlier = null)
        select(section)
    }

    fun close() {
        if (!_state.value.open) return
        stopWork()
        readerBusy = false
        listOf(previously, lastSeason, soFar).forEach { it.close(); it.settle() }
        _state.value = _state.value.copy(open = false, lastSeasonOpen = false, earlier = null)
        publish()
    }

    /** Shows [section] and gets what it needs. Moving across the tabs without choosing one never comes here. */
    fun select(section: CompanionSection) {
        val current = _state.value
        if (!current.open || section !in current.sections) return
        readerBusy = false
        _state.value = current.copy(section = section, lastSeasonOpen = false, earlier = null)
        load()
    }

    /** Gets the open section's text; also what "Try again" does. */
    fun load() {
        stopWork()
        val current = _state.value
        if (!current.open || background) return
        val playback = playback ?: return
        when {
            current.section == CompanionSection.JustSaid -> work = scope.launch { followLines(playback) }
            current.section == CompanionSection.SoFar -> loadSoFar(playback)
            current.lastSeasonOpen -> loadRecap(playback, RecapKind.LastSeason, lastSeason)
            else -> loadRecap(playback, RecapKind.Previously, previously)
        }
    }

    private fun loadRecap(playback: CompanionPlayback, kind: RecapKind, slot: RecapSlot) {
        slot.open()
        publish()
        follow(playback, kind, slot, at = { null })
    }

    private fun loadSoFar(playback: CompanionPlayback) {
        soFarAt = player.positionSeconds
        soFar.open()
        val tooEarly = soFarAt < SO_FAR_FLOOR_SECONDS
        if (tooEarly) soFar.clear()
        _state.value = _state.value.copy(soFarTooEarly = tooEarly)
        publish()
        if (tooEarly) return
        soFarSettled = false
        follow(
            playback, RecapKind.SoFar, soFar,
            at = {
                if (!soFarSettled) soFarAt = player.positionSeconds.coerceAtLeast(SO_FAR_FLOOR_SECONDS)
                soFarAt
            },
        )
    }

    private fun follow(
        playback: CompanionPlayback,
        kind: RecapKind,
        slot: RecapSlot,
        at: () -> Double?,
    ) {
        work = scope.launch {
            val owner = owner ?: return@launch
            RecapFollower(
                read = {
                    repository.api.read(
                        owner,
                        query(playback, at = at(), openLastSeason = kind == RecapKind.LastSeason),
                    )
                },
                ask = { asked ->
                    ask(owner, playback, asked).also { if (it.result is ApiResult.Success) soFarSettled = true }
                },
                onRead = onRead@{ read ->
                    if (read.isOff) return@onRead turnedOff()
                    receiveEarlier(read)
                    val section = read.section(kind)
                    if (section != null && section.status != RecapState.NotStarted) soFarSettled = true
                    // The film can have moved back while the answer was on its way.
                    if (kind != RecapKind.SoFar || !isPastPlayhead(section?.upToSeconds)) slot.receive(section, readerBusy)
                    publish()
                },
                onFailed = { _, failure -> fail(slot, failure) },
                onTranslationFailed = {
                    slot.failTranslation()
                    publish()
                },
                onReadFailed = { failure -> fail(slot, failure) },
            ).follow(listOf(kind))
        }
    }

    private fun fail(slot: RecapSlot, failure: RecapFailure) {
        if (failure is RecapFailure.AccessLost) return withdraw()
        slot.fail(failure)
        publish()
        offerRetry(slot)
    }

    /** The viewer may no longer read this title: its text, the panel and the button go. */
    private fun withdraw() = reset()

    /** The library was turned off while it played: its text and the panel go, and the offer is read anew. */
    private fun turnedOff() {
        reset()
        playback?.let(::loadOffer)
    }

    private suspend fun ask(
        owner: AuthScopeSnapshot,
        playback: CompanionPlayback,
        kind: RecapKind,
    ): CompanionAnswer<RecapSection> = repository.ask(owner) { reportAndAsk(owner, playback, kind) }

    private suspend fun reportAndAsk(
        owner: AuthScopeSnapshot,
        playback: CompanionPlayback,
        kind: RecapKind,
    ): CompanionAnswer<RecapSection> {
        // The server binds a request to the attempt's last accepted report, so that goes first, and
        // a new So far names the very position it carried.
        val position = player.positionSeconds
        if (kind == RecapKind.SoFar && !soFarSettled) soFarAt = position
        if (!player.reportProgress(playback.sessionId, position)) return CompanionAnswer(ApiResult.NetworkError(IllegalStateException("progress not accepted")))
        val attempt = player.attemptId(playback.sessionId)
            ?: return CompanionAnswer(ApiResult.Error(0, "playback_ended", "This playback has ended."))
        return repository.api.requestRecap(
            owner,
            playback.contentId,
            RecapRequest(
                fileId = playback.fileId.toString(),
                kind = kind.wire,
                playbackAttemptId = attempt,
                atSeconds = soFarAt.takeIf { kind == RecapKind.SoFar }?.let { (it * 1_000).toLong() / 1_000.0 },
                appLanguage = repository.appLanguage(),
            ),
        )
    }

    /** Makes "Try again" available once the server would accept it, while the section stays open. */
    private fun offerRetry(slot: RecapSlot) {
        val wait = slot.retryAfterSeconds ?: return
        retryTimer?.cancel()
        retryTimer = scope.launch {
            delay(wait * 1_000L)
            slot.allowRetry()
            publish()
        }
    }

    private suspend fun followLines(playback: CompanionPlayback) {
        val owner = owner ?: return
        val at = player.positionSeconds
        val language = player.subtitleLanguage
        fun show(status: JustSaidStatus, answer: DialogueLines? = null) {
            if (isPastPlayhead(at)) return
            _state.value = _state.value.copy(
                justSaid = JustSaidView(
                    status = status,
                    atSeconds = at,
                    lines = answer?.lines.orEmpty(),
                    fallbackLanguage = answer?.language?.takeIf { answer.fallback },
                ),
            )
        }
        show(JustSaidStatus.Preparing)
        var failures = 0
        while (true) {
            val answer = repository.api.lines(owner, playback.contentId, playback.fileId, at, language)
            val data = (answer.result as? ApiResult.Success)?.data
            when {
                answer.isAccessLost -> return withdraw()
                data == null -> {
                    if (!answer.isTransient || ++failures > RecapFollower.MAX_RETRIES) {
                        return show(JustSaidStatus.Failed)
                    }
                    delay(RecapFollower.waitMs(answer.retryAfterSeconds, failures))
                }
                data.state == DialogueLines.PREPARING -> delay(RecapFollower.waitMs(answer.retryAfterSeconds, attempt = 0))
                data.state == DialogueLines.READY -> return show(JustSaidStatus.Ready, data)
                data.state == DialogueLines.NO_SUBTITLES -> return show(JustSaidStatus.NoSubtitles)
                else -> return show(JustSaidStatus.Failed)
            }
        }
    }

    fun setLastSeasonOpen(open: Boolean) {
        val current = _state.value
        if (!current.open || current.section != CompanionSection.Previously) return
        _state.value = current.copy(lastSeasonOpen = open)
        load()
    }

    /** Opens the first page of earlier episodes, or the next one. Paging is free. */
    fun showEarlier() {
        if (!_state.value.open) return
        earlierPage = earlierCursor.takeIf { _state.value.earlier != null }
        loadEarlier()
    }

    private fun loadEarlier() {
        val playback = playback ?: return
        val owner = owner ?: return
        val cursor = earlierPage
        // Its place while it loads, so asking again asks for the same page.
        earlierCursor = cursor
        stopWork()
        _state.value = _state.value.copy(earlier = EarlierView())
        work = scope.launch {
            val answer = repository.api.earlier(owner, playback.contentId, playback.fileId, cursor)
            if (answer.isAccessLost) return@launch withdraw()
            val page = (answer.result as? ApiResult.Success)?.data
            // A failed page keeps its place, so asking again asks for the same one.
            earlierCursor = if (page != null) page.page?.nextCursor else cursor
            _state.value = _state.value.copy(
                earlier = EarlierView(
                    loading = false,
                    failed = page == null,
                    items = page?.items.orEmpty().filter { it.sentences.isNotEmpty() },
                    hasMore = page?.page?.hasMore == true && page.page.nextCursor != null,
                ),
            )
        }
    }

    fun hideEarlier() {
        if (_state.value.earlier == null) return
        earlierCursor = null
        _state.value = _state.value.copy(earlier = null)
        load()
    }

    /** Shows the open recap as written, or its translation again. */
    fun showOriginal(original: Boolean) {
        val playback = playback ?: return
        val owner = owner ?: return
        val current = _state.value
        val kind = when {
            current.section == CompanionSection.SoFar -> RecapKind.SoFar
            current.lastSeasonOpen -> RecapKind.LastSeason
            else -> RecapKind.Previously
        }
        val slot = slot(kind)
        slot.askOriginal(original)
        publish()
        if (!original) return
        stopWork()
        val at = slot.latestUpTo?.toDouble()
        work = scope.launch {
            val answer = repository.api.read(
                owner,
                query(playback, at = at, openLastSeason = kind == RecapKind.LastSeason, original = true),
            )
            if (answer.isAccessLost) return@launch withdraw()
            val read = (answer.result as? ApiResult.Success)?.data
            if (read?.isOff == true) return@launch turnedOff()
            if (read != null) slot.receiveOriginal(read.section(kind)) else slot.failOriginal()
            publish()
        }
    }

    /** The viewer is on the text, by focus or an opened line, so it must not change under them. */
    fun setReaderBusy(busy: Boolean) {
        if (readerBusy == busy) return
        readerBusy = busy
        if (busy) return
        listOf(previously, lastSeason, soFar).forEach { it.settle() }
        publish()
    }

    /** The playhead moved. Text from past it goes at once. */
    fun onPosition(positionSeconds: Double) {
        val current = _state.value
        if (current.offer == CompanionOffer.None) return
        // The point asked for counts too: its answer would be dropped, and nothing would ask again.
        val soFarPast = listOf(soFar.latestUpTo, soFar.shownUpTo, soFarAt).any { isPastPlayhead(it, positionSeconds) }
        val linesPast = isPastPlayhead(current.justSaid.atSeconds, positionSeconds)
        if (!soFarPast && !linesPast) return
        if (soFarPast) {
            soFar.clear()
            soFarAt = 0.0
        }
        if (linesPast) _state.value = current.copy(justSaid = JustSaidView())
        publish()
        if (!current.open) return
        val showing = if (current.section == CompanionSection.SoFar) soFarPast else linesPast && current.section == CompanionSection.JustSaid
        if (!showing) return
        stopWork()
        work = scope.launch {
            // Several seeks in a row settle first.
            delay(SEEK_SETTLE_MS)
            load()
        }
    }

    private fun isPastPlayhead(point: Number?, position: Double = player.positionSeconds): Boolean =
        point != null && point.toDouble() > position + PLAYHEAD_SLACK_SECONDS

    /** Nothing is asked for in the background. Coming back reads again. */
    fun setBackground(background: Boolean) {
        if (this.background == background) return
        this.background = background
        if (background) {
            stopWork()
            offerDue = offerJob?.isActive == true
            offerJob?.cancel()
            return
        }
        if (offerDue) playback?.let(::loadOffer)
        if (_state.value.open) {
            val earlier = _state.value.earlier
            // The page on screen is read again too: the viewer can have lost it meanwhile.
            if (earlier == null) load() else loadEarlier()
        }
    }

    private fun stopWork() {
        work?.cancel()
        work = null
        retryTimer?.cancel()
        retryTimer = null
    }

    private fun slot(kind: RecapKind): RecapSlot = when (kind) {
        RecapKind.SoFar -> soFar
        RecapKind.LastSeason -> lastSeason
        else -> previously
    }

    private fun receiveEarlier(read: WatchCompanionRead) {
        hasLastSeason = read.lastSeason.offersRecap
        earlierAvailable = read.earlierAvailable
        hasEarlierRecap = read.hasEarlierRecap
        // The closed row needs the episodes it covers; its text comes only when it is opened.
        if (lastSeason.section == null) lastSeason.receive(read.lastSeason, busy = false)
    }

    private fun query(
        playback: CompanionPlayback,
        at: Double? = null,
        openLastSeason: Boolean = false,
        original: Boolean = false,
    ) = CompanionReadQuery(
        contentId = playback.contentId,
        fileId = playback.fileId,
        openLastSeason = openLastSeason,
        at = at,
        appLanguage = repository.appLanguage(),
        original = original,
    )

    private fun publish() {
        val soFarView = soFar.view()
        val writing = soFarView.status == RecapStatus.Preparing && soFarView.bullets.isNotEmpty()
        _state.value = _state.value.copy(
            previously = previously.view(),
            hasLastSeason = hasLastSeason,
            lastSeason = lastSeason.view(),
            earlierAvailable = earlierAvailable,
            soFar = soFarView,
            soFarWritingUpTo = if (writing) (soFarAt.toInt() / SO_FAR_STEP_SECONDS) * SO_FAR_STEP_SECONDS else null,
        )
    }

    private companion object {
        /** Position reports wobble by a fraction of a second around a point. */
        const val PLAYHEAD_SLACK_SECONDS = 1.0
        const val SEEK_SETTLE_MS = 1_000L
    }
}
