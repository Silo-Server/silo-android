package org.siloserver.silo.companion

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.siloserver.silo.model.companion.EarlierEpisodes
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapEpisode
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

/** The movie or episode a title page recaps: always its own id, never the series'. */
data class CatchMeUpTarget(
    val contentId: String,
    /** The version the page would play, or null when the page has not resolved one. */
    val fileId: Int?,
    val isMovie: Boolean,
    /** The version is one part of a film split across files. */
    val isPart: Boolean = false,
    /** The first episode of the first season, not started: there is nothing before it. */
    val isUnstartedOpener: Boolean = false,
)

/** One earlier episode on the timeline. */
data class RecapStop(
    val episode: RecapEpisode,
    /** What the recap says of the episode; empty when it left the episode out. */
    val summary: String,
    /** Everything there is to read about it; empty until it is read. */
    val sentences: List<RecapBullet>,
    val translation: RecapTranslationView?,
) {
    val canOpen: Boolean get() = sentences.isNotEmpty()
}

data class CatchMeUpState(
    /** The server recaps and this library is on, so an episode card may offer it. */
    val offered: Boolean = false,
    /** What the page last read about, and whether that has something to recap. */
    val previewed: CatchMeUpTarget? = null,
    val previewHasRecap: Boolean = false,
    /** Set while the panel is open. */
    val target: CatchMeUpTarget? = null,
    /** Where Play would resume [target]; null until it is read, 0 when it would start over. */
    val resumeSeconds: Double? = null,
    val previously: RecapView = RecapView(),
    val stops: List<RecapStop> = emptyList(),
    /** The server recaps [target] up to the resume point, and has subtitles to do it from. */
    val hasSoFar: Boolean = false,
    val soFar: RecapView = RecapView(),
    /** The point being written while older text stays readable. */
    val soFarWritingUpTo: Int? = null,
    val hasLastSeason: Boolean = false,
    val lastSeasonOpen: Boolean = false,
    val lastSeason: RecapView = RecapView(),
    /** The whole recap's translation, whichever part of it carries one: first the one the viewer can switch. */
    val translation: RecapTranslationView? = null,
    /** How the other part's translation stands, while that differs: it is still written, or could not be. */
    val otherTranslation: RecapTranslationView? = null,
) {
    val open: Boolean get() = target != null

    /** There is an earlier season's recap, and this season has nothing before [target]. */
    val opensSeason: Boolean get() = previously.status == RecapStatus.Empty && hasLastSeason

    /** Whether the page's More menu has the row for [wanted]. */
    fun offers(wanted: CatchMeUpTarget?): Boolean = wanted != null && offered && when {
        previewed == wanted -> previewHasRecap
        // The read for a page that just changed its episode is still on its way.
        else -> !wanted.isMovie && !wanted.isUnstartedOpener
    }
}

/**
 * Catch Me Up on a title page, shared by the phone and TV apps: a timeline of
 * the season's earlier episodes, then the title up to where the viewer stopped.
 *
 * The page reads for free whether there is anything to recap. Only opening the
 * panel asks for the recaps, and only opening Last season or an episode asks
 * for those, see [RecapGrants]. Closing the panel ends every request.
 */
class CatchMeUpController(
    private val repository: WatchCompanionRepository,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(CatchMeUpState())
    val state: StateFlow<CatchMeUpState> = _state.asStateFlow()

    /** What the page shows now; its read can still be on its way. */
    private var previewTarget: CatchMeUpTarget? = null
    private var previewJob: Job? = null
    private var work: Job? = null
    private var detailsWork: Job? = null
    private var groupWork: Job? = null
    private var episodeWork: Job? = null
    private var originalWork: Job? = null

    /** The wait the server asked for before the earlier episodes are read again. */
    private var earlierPause: Job? = null
    private val retryTimers = mutableMapOf<RecapSlot, Job>()
    private var background = false
    private var soFarBusy = false

    /** Counts the panel's own answers, so a page's read that was sent before one is known. */
    private var panelReads = 0

    /** What the panel last had an answer about, and whether that had something to recap. */
    private var lastPanel: CatchMeUpTarget? = null
    private var lastPanelOffers = false
    private val grants = RecapGrants()

    /** Whose panel it is. */
    private var openedBy: AuthScopeSnapshot? = null

    /** Finds the version Play starts, while the page has not resolved it. */
    private var findVersion: (suspend () -> Int?)? = null

    private val previously = RecapSlot()
    private val soFar = RecapSlot(events = true)
    private val lastSeason = RecapSlot()
    private var details: List<RecappedEpisode> = emptyList()

    /** The recap [details] were read for. */
    private var detailsFor: List<RecapBullet>? = null
    private var originalDetails: List<RecappedEpisode>? = null
    private val refusedEpisodes = mutableSetOf<String>()
    private var openEpisode: String? = null

    /** Counts the viewer's openings, so a read that was sent before one is known. */
    private var episodeTurn = 0

    /** The viewer chose the text as written, or it is on its way. */
    private var wantsOriginal = false
    private var readFile: Int? = null

    /** So far's point in the last read, in steps; 0 without one. */
    private var readPoint: Int? = null

    /** The title page shows [target] as what Play would start. Reads what it can offer; it asks for nothing. */
    fun preview(target: CatchMeUpTarget?) {
        if (target == null) return
        val known = previewJob?.isActive == true || target == _state.value.previewed
        if (target == previewTarget && known) return
        // A page that returns shows no version for a moment. Reading again replaces that read.
        previewTarget = target
        readPreview(target)
    }

    private fun readPreview(target: CatchMeUpTarget) {
        previewJob?.cancel()
        if (background) return
        previewJob = scope.launch {
            // Browsing a rail changes the target with every card.
            delay(PREVIEW_SETTLE_MS)
            val owner = repository.api.captureOwner() ?: return@launch
            if (untilAnswered { repository.capability(owner) }.data?.recaps != true) {
                _state.value = _state.value.copy(offered = false, previewed = null, previewHasRecap = false)
                return@launch
            }
            var panelReadsBefore = 0
            val answer = untilAnswered {
                panelReadsBefore = panelReads
                repository.api.read(owner, query(target))
            }
            if (answer.isTurnedOff) return@launch end(answer.asRecapFailure())
            val read = answer.data
            val panel = _state.value.target?.takeIf { it.contentId == target.contentId }
            if (answer.isAccessLost && panel != null && (target.fileId == null || target.fileId == panel.fileId)) {
                return@launch withdraw()
            }
            // The panel can have read since, and knows better then.
            val isOlder = panelReads != panelReadsBefore && lastPanel?.isFor(target) == true
            _state.value = _state.value.copy(
                offered = if (read != null) !read.isOff else _state.value.offered,
                previewed = target,
                previewHasRecap = if (isOlder) lastPanelOffers else read?.offersRecap == true,
            )
            // It can know more than the open panel does, when it is about the same version.
            val open = panel ?: return@launch
            val file = read?.target?.fileId?.toIntOrNull() ?: target.fileId
            if (read == null || !read.isAbout(open) || file == null) return@launch
            val known = readFile ?: open.fileId
            when {
                known != null && file != known -> Unit
                readFile != null || read.isOff -> takeOther(read)
                // The panel's own first read can be older than this one.
                known != null -> load()
            }
        }
    }

    private fun WatchCompanionRead.isAbout(wanted: CatchMeUpTarget): Boolean =
        target == null || target.contentId == wanted.contentId

    /**
     * Opens the panel for [target], which is what asks for its recaps. A page
     * that does not know yet which version Play starts passes [findVersion]:
     * the panel shows at once, and nothing is read or asked for before the
     * version is known. Without one, the viewer can try again.
     */
    fun open(target: CatchMeUpTarget, findVersion: (suspend () -> Int?)? = null) {
        close()
        this.findVersion = findVersion
        _state.value = _state.value.copy(target = target)
        previously.open()
        soFar.open()
        grants.open(PREVIOUSLY, SO_FAR)
        load()
    }

    fun close() {
        stopWork()
        grants.clear()
        openedBy = null
        listOf(previously, soFar, lastSeason).forEach { it.close(); it.clear() }
        clearDetails()
        findVersion = null
        refusedEpisodes.clear()
        openEpisode = null
        readFile = null
        readPoint = null
        soFarBusy = false
        val current = _state.value
        _state.value = CatchMeUpState(
            offered = current.offered,
            previewed = current.previewed,
            previewHasRecap = current.previewHasRecap,
        )
    }

    /** Try again, under [kinds]: those of them that failed are asked for again. */
    fun retry(vararg kinds: RecapKind) {
        if (!_state.value.open) return
        kinds.filter { slot(it).hasFailed }.forEach { grants.open(RecapKey(it)) }
        readAgain()
    }

    /** Reads all of it again, under the permissions there are. */
    private fun readAgain() {
        previously.open()
        soFar.open()
        if (_state.value.lastSeasonOpen) lastSeason.open()
        load()
        if (_state.value.lastSeasonOpen) loadLastSeason()
    }

    private fun load() {
        if (background || !_state.value.open) return
        work?.cancel()
        publish()
        work = scope.launch {
            // Before the version is looked for: that takes a while, and the panel is this profile's.
            val owner = owner() ?: return@launch
            if (_state.value.target?.fileId == null) {
                val fileId = findVersion?.invoke()
                if (fileId == null) {
                    grants.clear()
                    listOf(previously, soFar).forEach { fail(it, RecapFailure.Failed(retryAfterSeconds = 0)) }
                    return@launch
                }
                _state.value = _state.value.copy(target = _state.value.target?.copy(fileId = fileId))
                findVersion = null
            }
            val target = _state.value.target ?: return@launch
            RecapFollower(
                grants = grants,
                read = { read(owner, target) },
                ask = { ask(owner, target, it) },
                onRead = {
                    receive(it)
                    loadDetails(owner, target)
                },
                onFailed = { kind, failure -> fail(slot(kind), failure) },
                onTranslationFailed = {
                    slot(it).failTranslation()
                    publish()
                },
                onReadFailed = { failure ->
                    // Text already on screen outlives a read that failed after it, but not lost access.
                    if (failure !is RecapFailure.Failed) {
                        end(failure)
                    } else {
                        val (stored, missing) = listOf(previously, soFar).partition { it.section?.status == RecapState.Ready }
                        // Nothing reads on for a translation either. The original stays.
                        stored.filter { it.section?.translation.need() != RecapNeed.Nothing }.forEach { it.failTranslation() }
                        publish()
                        missing.forEach { fail(it, failure) }
                    }
                },
                // So far is the quicker one, and the server writes it first.
            ).follow(listOf(RecapKind.SoFar, RecapKind.Previously))
        }
    }

    private fun receive(read: WatchCompanionRead) {
        dropOutdated(read)
        previously.receive(read.previously, busy = false)
        soFar.receive(read.soFar, soFarBusy)
        if (lastSeason.section == null) lastSeason.receive(read.lastSeason, busy = false)
        panelReads++
        lastPanel = _state.value.target
        lastPanelOffers = read.offersRecap
        val isPreviewed = _state.value.previewed?.let { lastPanel?.isFor(it) } == true
        _state.value = _state.value.copy(
            hasLastSeason = read.lastSeason.offersRecap,
            // The page's menu follows: what it was offered for can be gone.
            previewHasRecap = if (isPreviewed) read.offersRecap else _state.value.previewHasRecap,
        )
        publish()
        followOriginal()
    }

    /** Whether a panel for this is about what the [page] offers. */
    private fun CatchMeUpTarget.isFor(page: CatchMeUpTarget): Boolean =
        contentId == page.contentId && (page.fileId == null || page.fileId == fileId)

    /** Who asks and reads. The panel is not another profile's: its text and permissions go with the first one. */
    private suspend fun owner(): AuthScopeSnapshot? {
        val owner = repository.api.captureOwner() ?: return null
        val first = openedBy ?: owner.also { openedBy = it }
        if (owner.isSameIdentityAs(first) && owner.profileId == first.profileId) return owner
        withdraw()
        return null
    }

    /** Reads [target]. A recap for another episode than the one named must never show, nor say what is missing. */
    private suspend fun read(
        owner: AuthScopeSnapshot,
        target: CatchMeUpTarget,
        openLastSeason: Boolean = false,
        original: Boolean = false,
    ): CompanionAnswer<WatchCompanionRead> {
        val answer = repository.api.read(owner, query(target, openLastSeason, original))
        val read = (answer.result as? ApiResult.Success)?.data
        if (read == null || read.isAbout(target)) return answer
        return CompanionAnswer(ApiResult.Error(0, "other_title", "The answer is about another title."))
    }

    /** What a read says that was not sent for the recaps themselves. */
    private fun takeOther(read: WatchCompanionRead) {
        val movesSoFar = read.movesSoFar()
        if (dropOutdated(read) || movesSoFar) load()
    }

    /**
     * Takes away what [read] says the viewer may not see any more, even from
     * under them: all of it once the library is off or the file is another
     * one, and So far once Play would start before the point it covers. The
     * permissions for them go too. True when any text went.
     */
    private fun dropOutdated(read: WatchCompanionRead): Boolean {
        val isOtherFile = read.isOtherFile()
        readFile = read.file()
        val resume = read.target?.resumeSeconds ?: 0.0
        if (readPoint != null && read.movesSoFar()) grants.revokeRead(SO_FAR)
        readPoint = read.point()
        fun isPast(point: Int?) = point != null && (read.soFar == null || point > resume)
        val shownIsPast = isPast(soFar.shownUpTo)
        val waitingIsPast = isPast(soFar.latestUpTo)
        // Off ends what the viewer asked for, whichever read says so.
        if (read.isOff) grants.clear() else if (isOtherFile) grants.revokeRead()
        for (key in listOf(PREVIOUSLY, SO_FAR, LAST_SEASON)) grants.onAnyRead(key, read.section(key.kind))
        if (read.isOff || isOtherFile) {
            clearDetails()
            listOf(previously, soFar, lastSeason).forEach { it.clear() }
        }
        if (shownIsPast) soFar.clear() else if (waitingIsPast) soFar.dropWaiting()
        _state.value = _state.value.copy(
            offered = !read.isOff,
            resumeSeconds = resume,
            hasSoFar = read.soFar?.offersRecap == true,
        )
        return read.isOff || isOtherFile || shownIsPast || waitingIsPast
    }

    private fun WatchCompanionRead.file(): Int? = target?.fileId?.toIntOrNull() ?: _state.value.target?.fileId

    private fun WatchCompanionRead.isOtherFile(): Boolean = readFile != null && file() != readFile

    private fun WatchCompanionRead.point(): Int =
        if (soFar == null) 0 else (target?.resumeSeconds ?: 0.0).toInt() / SO_FAR_STEP_SECONDS

    /** The viewer has watched some of it since, elsewhere: So far has another point now, which only [load] reads. */
    private fun WatchCompanionRead.movesSoFar(): Boolean = point() != (readPoint ?: 0)

    /** Access is lost or recaps are off, whichever call learned of it: nothing more is asked for here. */
    private fun end(failure: RecapFailure) {
        if (failure !is RecapFailure.Off) return withdraw()
        stopWork()
        grants.clear()
        val slots = listOf(previously, soFar, lastSeason)
        // What is stored stays readable while nobody can write more, but not once an admin turned it off.
        if (failure.feature) {
            repository.forgetCapability()
            // The page's own read can still be out, with an answer from before.
            previewJob?.cancel()
            clearDetails()
            slots.forEach { it.clear() }
            _state.value = _state.value.copy(
                previewed = null, previewHasRecap = false, offered = false, hasSoFar = false, hasLastSeason = false,
            )
        }
        slots.forEach { it.turnOff(failure) }
        publish()
    }

    /** True when [answer] says that there is nothing here for the viewer any more, which ends the panel's work. */
    private fun endedBy(answer: CompanionAnswer<*>): Boolean =
        (answer.isAccessLost || answer.isTurnedOff).also { if (it) end(answer.asRecapFailure()) }

    private fun fail(slot: RecapSlot, failure: RecapFailure) {
        if (failure !is RecapFailure.Failed) return end(failure)
        if (!slot.fail(failure)) return
        publish()
        retryTimers.remove(slot)?.cancel()
        val wait = failure.retryAfterSeconds ?: return
        retryTimers[slot] = scope.launch {
            delay(wait * 1_000L)
            slot.allowRetry()
            publish()
        }
    }

    /** The viewer may no longer read this title: its text goes, and the page stops offering it. Play stays. */
    private fun withdraw() {
        stopWork()
        grants.clear()
        previewJob?.cancel()
        previewTarget = null
        clearDetails()
        listOf(previously, soFar, lastSeason).forEach {
            it.clear()
            it.fail(RecapFailure.AccessLost)
        }
        _state.value = _state.value.copy(
            previewed = null, previewHasRecap = false, offered = false, hasSoFar = false, hasLastSeason = false,
        )
        publish()
    }

    /**
     * What the stored recap notes in each episode, which the timeline opens
     * into. It is read with its own recap, without waiting for So far, and a
     * recap of other episodes drops what was read for the last one.
     */
    private fun loadDetails(owner: AuthScopeSnapshot, target: CatchMeUpTarget) {
        val recap = previously.section?.takeIf { it.status == RecapState.Ready }?.bullets ?: return dropDetails()
        val file = readFile ?: return
        if (target.isMovie) return
        if (recap == detailsFor) {
            // The background can have cut an opened episode's translation short.
            if (episodeWork?.isActive != true) resumeEpisode()
            return
        }
        if (recap.episodeIds() != detailsFor?.episodeIds()) {
            details = emptyList()
            originalDetails = null
            publish()
        }
        detailsFor = recap
        detailsWork?.cancel()
        detailsWork = scope.launch {
            var failures = 0
            var turn = episodeTurn
            var answer = earlier(owner, target, file, original = false)
            while (answer.isTransient && ++failures <= RecapFollower.MAX_RETRIES) {
                delay(RecapFollower.waitMs(answer.retryAfterSeconds, failures))
                turn = episodeTurn
                answer = earlier(owner, target, file, original = false)
            }
            if (endedBy(answer)) return@launch
            val episodes = answer.episodes
            if (episodes == null) {
                // The next read of the recap, or the viewer opening an episode, tries again.
                detailsFor = null
                val opened = openEpisode ?: return@launch
                // Opened while the last try was out, it has not had a read of its own yet.
                if (turn != episodeTurn) loadDetails(owner, target) else grants.revoke(episodeKey(opened))
                return@launch
            }
            details = episodes
            // Sent since the viewer opened an episode, it is the read that says what they may ask for.
            openEpisode?.takeIf { turn == episodeTurn }?.let { grants.onRead(episodeKey(it), episodes.translationNeed(it)) }
            publish()
            // The viewer can have opened an episode before its text was here.
            resumeEpisode()
        }
    }

    private fun clearDetails() {
        dropDetails()
        originalWork?.cancel()
        wantsOriginal = false
    }

    /** The episodes' own events go with the recap they were read for. */
    private fun dropDetails() {
        // An answer still on its way would bring them back.
        detailsWork?.cancel()
        episodeWork?.cancel()
        detailsFor = null
        if (details.isEmpty() && originalDetails == null) return
        details = emptyList()
        originalDetails = null
        publish()
    }

    private val CompanionAnswer<EarlierEpisodes>.episodes: List<RecappedEpisode>?
        get() = (result as? ApiResult.Success)?.data?.items

    private fun List<RecapBullet>.episodeIds(): Set<String> = mapNotNullTo(mutableSetOf()) { it.episode?.id }

    private suspend fun earlier(
        owner: AuthScopeSnapshot,
        target: CatchMeUpTarget,
        file: Int,
        original: Boolean,
    ): CompanionAnswer<EarlierEpisodes> {
        earlierPause?.join()
        val answer = repository.api.earlier(
            owner, target.contentId, file,
            recapped = true, appLanguage = repository.appLanguage(), original = original,
        )
        val wait = answer.retryAfterSeconds?.takeIf { answer.isTransient }
        if (wait != null) earlierPause = scope.launch { delay(wait * 1_000L) }
        return answer
    }

    fun setLastSeasonOpen(open: Boolean) {
        if (!_state.value.open) return
        _state.value = _state.value.copy(lastSeasonOpen = open)
        groupWork?.cancel()
        if (open) {
            grants.open(LAST_SEASON)
            lastSeason.open()
            loadLastSeason()
        } else {
            grants.revoke(LAST_SEASON)
            lastSeason.close()
            publish()
        }
    }

    private fun loadLastSeason() {
        if (background || !_state.value.open) return
        groupWork?.cancel()
        publish()
        groupWork = scope.launch {
            val target = _state.value.target ?: return@launch
            val owner = owner() ?: return@launch
            RecapFollower(
                grants = grants,
                read = { read(owner, target, openLastSeason = true) },
                ask = { ask(owner, target, it) },
                onRead = {
                    val movesSoFar = it.movesSoFar()
                    val dropped = dropOutdated(it)
                    lastSeason.receive(it.lastSeason, busy = false)
                    if (dropped || movesSoFar) load() else publish()
                    followOriginal()
                },
                onFailed = { _, failure -> fail(lastSeason, failure) },
                onTranslationFailed = {
                    lastSeason.failTranslation()
                    publish()
                },
                onReadFailed = { failure ->
                    // Text on screen is only waiting for its translation.
                    if (failure is RecapFailure.Failed && lastSeason.hasText) {
                        lastSeason.failTranslation()
                        publish()
                    } else {
                        fail(lastSeason, failure)
                    }
                },
            ).follow(listOf(RecapKind.LastSeason))
        }
    }

    /** The viewer opened an episode. Its events are stored, so this asks only for their translation. */
    fun openEpisode(episodeId: String) {
        closeEpisode()
        openEpisode = episodeId
        // The text as written needs no translation.
        if (!wantsOriginal) openEpisodeGrant(episodeId)
        if (detailsFor == null) scope.launch { readDetails() } else resumeEpisode()
    }

    private suspend fun readDetails() {
        val owner = owner() ?: return
        if (!background) loadDetails(owner, _state.value.target ?: return)
    }

    private fun List<RecappedEpisode>.translationNeed(episodeId: String): RecapNeed =
        firstOrNull { it.episode.id == episodeId }?.translation.need()

    private fun openEpisodeGrant(episodeId: String) {
        episodeTurn++
        refusedEpisodes -= episodeId
        grants.open(episodeKey(episodeId))
    }

    private fun episodeKey(episodeId: String) = RecapKey(RecapKind.Episode, episodeId)

    /** Goes on with the opened episode, asking for no more than the viewer has. */
    private fun resumeEpisode() {
        val episodeId = openEpisode ?: return
        episodeWork?.cancel()
        val target = _state.value.target ?: return
        val file = readFile ?: return
        if (background || details.firstOrNull { it.episode.id == episodeId }?.needsTranslation() != true) return
        if (episodeId in refusedEpisodes || wantsOriginal) return
        episodeWork = scope.launch {
            val owner = owner() ?: return@launch
            translateEpisode(owner, target, file, episodeId)
        }
    }

    private suspend fun translateEpisode(owner: AuthScopeSnapshot, target: CatchMeUpTarget, file: Int, episodeId: String) {
        val key = episodeKey(episodeId)
        var failures = 0
        while (true) {
            // Read first here too: another viewer can have had it translated since.
            val read = earlier(owner, target, file, original = false)
            if (endedBy(read)) return
            val page = read.episodes
            if (page == null) {
                if (++failures > RecapFollower.MAX_RETRIES) return refuse(episodeId)
                delay(RecapFollower.waitMs(read.retryAfterSeconds, failures))
                continue
            }
            details = page
            publish()
            val need = page.translationNeed(episodeId)
            val mayAsk = grants.onRead(key, need)
            when (need) {
                RecapNeed.Translating -> delay(RecapFollower.POLL_MS)
                RecapNeed.Translation -> {
                    if (!mayAsk) return refuse(episodeId)
                    val answer = ask(owner, target, RecapKind.Episode, episodeId)
                    if (answer.result !is ApiResult.Success) {
                        val failure = answer.asRecapFailure()
                        return if (failure is RecapFailure.Failed) refuse(episodeId) else end(failure)
                    }
                    delay(RecapFollower.waitMs(answer.retryAfterSeconds, attempt = 0))
                }
                else -> return
            }
        }
    }

    private fun refuse(episodeId: String) {
        grants.revoke(episodeKey(episodeId))
        refusedEpisodes += episodeId
        publish()
    }

    private fun RecappedEpisode.needsTranslation(): Boolean = translation.need() != RecapNeed.Nothing

    fun closeEpisode() {
        openEpisode?.let { grants.revoke(episodeKey(it)) }
        openEpisode = null
        episodeWork?.cancel()
    }

    /** The viewer is on the title's own recap, so newer text waits until they leave it. */
    fun setSoFarBusy(busy: Boolean) {
        if (soFarBusy == busy) return
        soFarBusy = busy
        if (busy) return
        soFar.settle()
        publish()
        followOriginal()
    }

    /** Shows the whole recap as written, or translated again. */
    fun showOriginal(original: Boolean) {
        if (!_state.value.open) return
        listOf(previously, soFar, lastSeason).forEach { it.askOriginal(original) }
        wantsOriginal = original
        publish()
        originalWork?.cancel()
        if (!original) {
            openEpisode?.let(::openEpisodeGrant)
            return resumeEpisode()
        }
        openEpisode?.let { grants.revoke(episodeKey(it)) }
        episodeWork?.cancel()
        readOriginal()
    }

    /** The viewer reads the text as written, so a recap that came after they chose that is read that way too. */
    private fun followOriginal() {
        if (!wantsOriginal) return
        val late = translatedSlots().filterNot { it === soFar && soFarBusy }
        // The read that is on its way looks again once it is done.
        val onItsWay = originalWork?.isActive == true && late.all { it.asksOriginal }
        if (late.isEmpty() || onItsWay) return
        late.forEach { it.askOriginal(true) }
        readOriginal()
    }

    /** The recaps on screen whose original is still to be read. A closed Last season has no text to read. */
    private fun translatedSlots(): List<RecapSlot> =
        listOfNotNull(previously, soFar, lastSeason.takeIf { _state.value.lastSeasonOpen }).filter { it.lacksOriginal }

    private fun readOriginal() {
        val target = _state.value.target ?: return
        val wanted = translatedSlots()
        originalWork?.cancel()
        originalWork = scope.launch {
            val owner = owner() ?: return@launch
            val group = _state.value.lastSeasonOpen
            val answer = read(owner, target, openLastSeason = group, original = true)
            val read = (answer.result as? ApiResult.Success)?.data
            if (endedBy(answer)) return@launch
            if (read == null) {
                wanted.forEach { it.failOriginal() }
                wantsOriginal = false
                publish()
                return@launch resumeEpisode()
            }
            val movesSoFar = read.movesSoFar()
            val isGone = read.isOff || read.isOtherFile()
            dropOutdated(read)
            if (isGone) {
                listOf(previously, soFar, lastSeason).forEach { it.askOriginal(false) }
                wantsOriginal = false
                return@launch load()
            }
            // Text for another point than the one on screen would not go when that point does.
            val soFarMoved = soFar in wanted && read.soFar?.upToSeconds != soFar.shownUpTo
            if (soFarMoved) soFar.failOriginal()
            // Before anything else is waited for: the viewer can end this read, and nothing else would load So far.
            if (movesSoFar || soFarMoved) load()
            if (previously in wanted) previously.receiveOriginal(read.previously)
            if (soFar in wanted && !soFarMoved) soFar.receiveOriginal(read.soFar)
            if (lastSeason in wanted) lastSeason.receiveOriginal(read.lastSeason)
            val file = readFile
            // The episodes' events belong to that recap; without it they are not the viewer's to read.
            fun hasEpisodes() = !target.isMovie && previously.section?.status == RecapState.Ready
            if (file != null && hasEpisodes()) {
                val earlier = earlier(owner, target, file, original = true)
                if (endedBy(earlier)) return@launch
                originalDetails = earlier.episodes.takeIf { hasEpisodes() }
            }
            publish()
            // Another recap can have come, or been opened, since this read was sent.
            if (translatedSlots().any { it.asksOriginal && it !in wanted }) readOriginal()
        }
    }

    /** Nothing is asked for in the background. Coming back reads again, and is no choice of the viewer's. */
    fun setBackground(background: Boolean) {
        if (this.background == background) return
        this.background = background
        if (background) {
            stopWork()
            previewJob?.cancel()
            return
        }
        // The viewer can be back from watching some of it.
        previewTarget?.let(::readPreview)
        if (!_state.value.open) return
        readAgain()
        if (wantsOriginal) showOriginal(true)
    }

    private fun stopWork() {
        // A read cut short is read again.
        if (details.isEmpty() || detailsWork?.isActive == true) detailsFor = null
        listOf(work, detailsWork, groupWork, episodeWork, originalWork).forEach { it?.cancel() }
        retryTimers.values.forEach { it.cancel() }
        retryTimers.clear()
    }

    private suspend fun ask(
        owner: AuthScopeSnapshot,
        target: CatchMeUpTarget,
        kind: RecapKind,
        episodeId: String? = null,
    ): CompanionAnswer<RecapSection> = repository.ask(owner, target.contentId, grants, RecapKey(kind, episodeId)) {
        if (episodeId == null && slot(kind).reopen()) publish()
        // No attempt and no position: the server uses the profile's own resume point.
        RecapRequest(
            fileId = (readFile ?: target.fileId)?.toString(),
            kind = kind.wire,
            episodeId = episodeId,
            appLanguage = repository.appLanguage(),
        )
    }

    private fun slot(kind: RecapKind): RecapSlot = when (kind) {
        RecapKind.SoFar -> soFar
        RecapKind.LastSeason -> lastSeason
        else -> previously
    }

    private fun query(target: CatchMeUpTarget, openLastSeason: Boolean = false, original: Boolean = false) =
        CompanionReadQuery(
            contentId = target.contentId,
            fileId = target.fileId,
            titlePage = true,
            openLastSeason = openLastSeason,
            appLanguage = repository.appLanguage(),
            original = original,
        )

    private fun publish() {
        val previouslyView = previously.view()
        val soFarView = soFar.view()
        val writing = soFarView.status == RecapStatus.Preparing && soFarView.bullets.isNotEmpty()
        val showsOriginal = previously.asksOriginal && (previously.hasOriginal || soFar.hasOriginal)
        val translations = listOfNotNull(previouslyView.translation, soFarView.translation)
        val translation = translations.firstOrNull { it.canSwitch } ?: translations.firstOrNull()
        val shownDetails = if (showsOriginal) originalDetails ?: details else details
        _state.value = _state.value.copy(
            previously = previouslyView,
            soFar = soFarView,
            soFarWritingUpTo = _state.value.resumeSeconds?.takeIf { writing }
                ?.let { it.toInt() / SO_FAR_STEP_SECONDS * SO_FAR_STEP_SECONDS },
            lastSeason = lastSeason.view(),
            stops = recapTimeline(previouslyView.bullets, shownDetails) {
                it.translationView(refused = it.episode.id in refusedEpisodes)
            },
            translation = translation,
            otherTranslation = translations.firstOrNull { it != translation && !it.canSwitch },
        )
    }

    private companion object {
        const val PREVIEW_SETTLE_MS = 400L

        val PREVIOUSLY = RecapKey(RecapKind.Previously)
        val SO_FAR = RecapKey(RecapKind.SoFar)
        val LAST_SEASON = RecapKey(RecapKind.LastSeason)
    }
}

private fun RecappedEpisode.translationView(refused: Boolean): RecapTranslationView? = when {
    translation == null || translation.status == RecapState.Ready -> null
    refused || translation.status == RecapState.Failed -> RecapTranslationView.Failed
    else -> RecapTranslationView.Translating
}

/**
 * The earlier episodes, oldest first: the ones the recap cites, and the ones it
 * read but left out, each with everything there is to read about it.
 */
internal fun recapTimeline(
    bullets: List<RecapBullet>,
    details: List<RecappedEpisode>,
    translationOf: (RecappedEpisode) -> RecapTranslationView? = { null },
): List<RecapStop> {
    val cited = bullets.filter { it.episode != null }.groupBy { it.episode!!.id }
    val read = details.associateBy { it.episode.id }
    return (cited.keys + read.keys).map { id ->
        val detail = read[id]
        val said = cited[id].orEmpty()
        RecapStop(
            episode = detail?.episode ?: said.first().episode!!,
            summary = said.joinToString(" ") { it.text },
            // Before the episode's own events are here, its bullets still open to their lines.
            sentences = detail?.sentences?.takeIf { it.isNotEmpty() } ?: said,
            translation = detail?.let(translationOf),
        )
    }.sortedWith(compareBy({ it.episode.season }, { it.episode.number }))
}
