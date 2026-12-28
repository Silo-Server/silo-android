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
import org.siloserver.silo.model.companion.RecappedEpisode
import org.siloserver.silo.model.companion.WatchCompanionCapability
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
 * offer. It asks for a recap only when the viewer opens its section or chooses
 * Try again, see [RecapGrants]. Closing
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

    private val grants = RecapGrants()

    /** The one piece of work an open section has. */
    private var work: Job? = null

    /** The original of the open section, read beside [work]. */
    private var originalWork: Job? = null
    private val retryTimers = mutableMapOf<RecapSlot, Job>()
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
     * Whether [soFarAt] stays put. Until a read has answered, it follows the film. From then on
     * the reads, the request and a translation are for that point, until the viewer opens So far
     * again or moves back before it.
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
        grants.clear()
        owner = null
        listOf(previously, lastSeason, soFar).forEach { it.close(); it.clear() }
        hasLastSeason = false
        earlierAvailable = false
        hasEarlierRecap = false
        earlierCursor = null
        soFarAt = 0.0
        soFarSettled = false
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
            val capability = untilAnswered { repository.capability(owner) }.data ?: return@launch withdraw()
            // A library can be off while the server is on; only this read knows. It starts nothing.
            if (!capability.recaps) return@launch showOffer(playback, capability, read = null)
            val answer = untilAnswered(onMissed = { showOffer(playback, capability, read = null) }) {
                repository.api.read(owner, query(playback))
            }
            when {
                // Just said can be open by now, with lines the viewer may no longer read.
                answer.isAccessLost -> withdraw()
                // Turned off since the capability was read. That goes for Just said too.
                answer.isTurnedOff -> {
                    repository.forgetCapability()
                    withdraw()
                }
                else -> showOffer(playback, capability, answer.data)
            }
        }
    }

    private fun showOffer(playback: CompanionPlayback, capability: WatchCompanionCapability, read: WatchCompanionRead?) {
        if (playback != this.playback) return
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
        grants.clear()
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
        grants.clear()
        when (section) {
            CompanionSection.Previously -> openGrant(RecapKind.Previously)
            CompanionSection.SoFar -> openGrant(RecapKind.SoFar)
            // Its lines are read for free.
            CompanionSection.JustSaid -> Unit
        }
        load()
    }

    /** Try again under the recap of [kind], which is asked for again. */
    fun retry(kind: RecapKind) {
        if (!_state.value.open) return
        openGrant(kind)
        load()
    }

    /** The viewer chose the recap of [kind]. */
    private fun openGrant(kind: RecapKind) {
        grants.open(RecapKey(kind))
        // So far is for where they are now.
        if (kind == RecapKind.SoFar) soFarSettled = false
    }

    /** Gets the open section's text, asking for no more than the viewer has. */
    private fun load() {
        stopWork()
        val current = _state.value
        if (!current.open || background) return
        val playback = playback ?: return
        when {
            current.section == CompanionSection.JustSaid -> work = scope.launch { followLines(playback) }
            current.section == CompanionSection.SoFar -> loadSoFar(playback)
            else -> {
                previously.open()
                if (current.lastSeasonOpen) lastSeason.open()
                publish()
                follow(playback, listOfNotNull(RecapKind.Previously, RecapKind.LastSeason.takeIf { current.lastSeasonOpen }), at = { null })
            }
        }
    }

    private fun loadSoFar(playback: CompanionPlayback) {
        if (!soFarSettled) soFarAt = player.positionSeconds
        soFar.open()
        val tooEarly = soFarAt < SO_FAR_FLOOR_SECONDS
        if (tooEarly) {
            soFar.clear()
            // There was nothing to ask for when the viewer opened it.
            grants.revoke(SO_FAR)
        }
        _state.value = _state.value.copy(soFarTooEarly = tooEarly)
        publish()
        if (tooEarly) return
        follow(
            playback, listOf(RecapKind.SoFar),
            at = {
                if (!soFarSettled) soFarAt = player.positionSeconds.coerceAtLeast(SO_FAR_FLOOR_SECONDS)
                soFarAt
            },
        )
    }

    private fun follow(
        playback: CompanionPlayback,
        kinds: List<RecapKind>,
        at: () -> Double?,
    ) {
        work = scope.launch {
            val owner = owner ?: return@launch
            RecapFollower(
                grants = grants,
                read = {
                    repository.api.read(
                        owner,
                        query(playback, at = at(), openLastSeason = RecapKind.LastSeason in kinds),
                    )
                },
                ask = { ask(owner, playback, it) },
                // A slow answer or minutes of reading pictures, and the film has played on meanwhile. The server takes
                // no request that far back, so the one that is still to go out is for where the viewer is now.
                isOutdated = { read ->
                    val outdated = RecapKind.SoFar in kinds && isFarFromSoFar() &&
                        grants.owes(SO_FAR, read.soFar.need(), read.soFar?.language)
                    if (outdated) soFarSettled = false
                    outdated
                },
                onRead = onRead@{ read ->
                    if (read.isOff) return@onRead turnedOff()
                    receiveEarlier(read)
                    if (RecapKind.SoFar in kinds) soFarSettled = true
                    for (kind in kinds) {
                        val section = read.section(kind)
                        // The film can have moved back while the answer was on its way.
                        if (!isPastPlayhead(section?.upToSeconds)) slot(kind).receive(section, readerBusy)
                    }
                    publish()
                },
                onFailed = { kind, failure -> fail(slot(kind), failure) },
                onTranslationFailed = {
                    slot(it).failTranslation()
                    publish()
                },
                onReadFailed = { failure ->
                    when (failure) {
                        is RecapFailure.AccessLost -> withdraw()
                        is RecapFailure.Off -> end(failure)
                        is RecapFailure.Failed -> kinds.forEach { fail(slot(it), failure) }
                    }
                },
            ).follow(kinds)
        }
    }

    private fun fail(slot: RecapSlot, failure: RecapFailure.Failed) {
        if (!slot.fail(failure)) return
        publish()
        offerRetry(slot)
    }

    /** There is nothing here for the viewer, or no longer: the text, the panel and the button go. */
    private fun withdraw() = reset()

    /** True when [answer] says that there is nothing here for the viewer any more, which closes the panel. */
    private fun endedBy(answer: CompanionAnswer<*>): Boolean {
        if (answer.isAccessLost) withdraw() else if (answer.isTurnedOff) turnedOff() else return false
        return true
    }

    /** Recaps are off: nothing more is asked for. Once an admin turned them off the panel goes, else what is stored stays. */
    private fun end(failure: RecapFailure.Off) {
        if (failure.feature) return turnedOff()
        stopWork()
        grants.clear()
        listOf(previously, lastSeason, soFar).forEach { it.turnOff(failure) }
        publish()
    }

    /** An admin turned it off while the film played: the text and the panel go, and the offer is read anew. */
    private fun turnedOff() {
        repository.forgetCapability()
        reset()
        playback?.let(::loadOffer)
    }

    private suspend fun ask(
        owner: AuthScopeSnapshot,
        playback: CompanionPlayback,
        kind: RecapKind,
    ): CompanionAnswer<RecapSection> = repository.ask(owner, playback.contentId, grants, RecapKey(kind)) {
        // Too far from it, the server refuses the point. The viewer can choose the one they are at.
        if (kind == RecapKind.SoFar && isFarFromSoFar()) return@ask null
        if (slot(kind).reopen()) publish()
        // The server binds a request to the attempt's last accepted report, so that goes first.
        val position = player.positionSeconds
        val accepted = player.reportProgress(playback.sessionId, position)
        val attempt = if (accepted) player.attemptId(playback.sessionId) else null
        attempt?.let {
            RecapRequest(
                fileId = playback.fileId.toString(),
                kind = kind.wire,
                playbackAttemptId = it,
                // The point that was read, which the film can have passed by a second or two.
                atSeconds = soFarAt.takeIf { kind == RecapKind.SoFar }?.let { at -> (at * 1_000).toLong() / 1_000.0 },
                appLanguage = repository.appLanguage(),
            )
        }
    }

    /** The point the server stores for [soFarAt]. */
    private fun soFarPoint(): Int = soFarAt.toInt() / SO_FAR_STEP_SECONDS * SO_FAR_STEP_SECONDS

    private fun isFarFromSoFar(): Boolean = player.positionSeconds > soFarAt + REPORT_WINDOW_SECONDS

    /** Makes "Try again" available once the server would accept it, while the section stays open. */
    private fun offerRetry(slot: RecapSlot) {
        retryTimers.remove(slot)?.cancel()
        val wait = slot.retryAfterSeconds ?: return
        retryTimers[slot] = scope.launch {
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
            val view = JustSaidView(
                status = status,
                atSeconds = at,
                lines = answer?.lines.orEmpty(),
                fallbackLanguage = answer?.language?.takeIf { answer.fallback },
            )
            when {
                !view.isPast(player.positionSeconds) -> _state.value = _state.value.copy(justSaid = view)
                // Too small a move back to have started this again.
                view.lines.isNotEmpty() -> load()
            }
        }
        show(JustSaidStatus.Preparing)
        var failures = 0
        while (true) {
            val answer = repository.api.lines(owner, playback.contentId, playback.fileId, at, language)
            val data = (answer.result as? ApiResult.Success)?.data
            // The server can take minutes to read the subtitles: only failures in a row end the wait.
            if (data != null) failures = 0
            when {
                endedBy(answer) -> return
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
        if (open) openGrant(RecapKind.LastSeason) else grants.revoke(LAST_SEASON)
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
            if (endedBy(answer)) return@launch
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
        originalWork?.cancel()
        if (!original) return
        val at = slot.latestUpTo?.toDouble()
        originalWork = scope.launch {
            val answer = repository.api.read(
                owner,
                query(playback, at = at, openLastSeason = kind == RecapKind.LastSeason, original = true),
            )
            if (endedBy(answer)) return@launch
            val read = (answer.result as? ApiResult.Success)?.data
            if (read?.isOff == true) return@launch turnedOff()
            // An older recap of So far says nothing of the point that is asked for.
            if (read != null && (kind != RecapKind.SoFar || at?.toInt() == soFarPoint())) {
                grants.onAnyRead(RecapKey(kind), read.section(kind))
            }
            // Another point's recap can have come meanwhile. It shows as it is, with its own switch.
            if (!slot.asksOriginal) return@launch
            val section = read?.section(kind)
            if (section?.upToSeconds == slot.shownUpTo) slot.receiveOriginal(section) else slot.failOriginal()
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
        val soFarPast = listOf(soFar.latestUpTo, soFar.shownUpTo, soFarPoint()).any { isPastPlayhead(it, positionSeconds) }
        val linesPast = current.justSaid.isPast(positionSeconds)
        if (!soFarPast && !linesPast) return
        if (soFarPast) {
            // The viewer opened it for where playback was.
            grants.revokeRead(SO_FAR)
            soFar.clear()
            soFarAt = 0.0
            soFarSettled = false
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

    private fun isPastPlayhead(point: Int?, position: Double = player.positionSeconds): Boolean =
        point != null && point > position

    /** A line is past once the playhead is before its end; an answer without lines, once its place is well behind. */
    private fun JustSaidView.isPast(position: Double): Boolean =
        if (lines.isEmpty()) atSeconds > position + PLAYHEAD_SLACK_SECONDS else lines.any { maxOf(it.startSeconds, it.endSeconds) > position }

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
        originalWork?.cancel()
        originalWork = null
        retryTimers.values.forEach { it.cancel() }
        retryTimers.clear()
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
            soFarWritingUpTo = if (writing) soFarPoint() else null,
        )
    }

    private companion object {
        /** Position reports wobble by a fraction of a second around a point. */
        const val PLAYHEAD_SLACK_SECONDS = 1.0
        const val SEEK_SETTLE_MS = 1_000L

        /** How far So far's point may be from the reported position. */
        const val REPORT_WINDOW_SECONDS = 30

        val SO_FAR = RecapKey(RecapKind.SoFar)
        val LAST_SEASON = RecapKey(RecapKind.LastSeason)
    }
}
