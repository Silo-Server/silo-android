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
    /** The server recaps [target] up to the resume point. */
    val hasSoFar: Boolean = false,
    val soFar: RecapView = RecapView(),
    /** The point being written while older text stays readable. */
    val soFarWritingUpTo: Int? = null,
    val hasLastSeason: Boolean = false,
    val lastSeasonOpen: Boolean = false,
    val lastSeason: RecapView = RecapView(),
    /** The whole recap's translation, whichever part of it carries one. */
    val translation: RecapTranslationView? = null,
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
 * for those. Closing the panel ends every request.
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
    private var retryTimer: Job? = null
    private var background = false
    private var soFarBusy = false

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

    /** The viewer chose the text as written, or it is on its way. */
    private var wantsOriginal = false
    private var readFile: Int? = null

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
            if (repository.capability(owner)?.recaps != true) {
                _state.value = _state.value.copy(offered = false, previewed = null, previewHasRecap = false)
                return@launch
            }
            val answer = repository.api.read(owner, query(target))
            val read = (answer.result as? ApiResult.Success)?.data
            // A read that failed says nothing of the library, so an earlier answer stands.
            if (read == null && answer.isTransient) return@launch
            _state.value = _state.value.copy(
                offered = if (read != null) !read.isOff else _state.value.offered,
                previewed = target,
                previewHasRecap = read?.offersRecap == true,
            )
        }
    }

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
        load()
    }

    fun close() {
        stopWork()
        listOf(previously, soFar, lastSeason).forEach { it.close(); it.clear() }
        clearDetails()
        findVersion = null
        refusedEpisodes.clear()
        openEpisode = null
        readFile = null
        soFarBusy = false
        val current = _state.value
        _state.value = CatchMeUpState(
            offered = current.offered,
            previewed = current.previewed,
            previewHasRecap = current.previewHasRecap,
        )
    }

    /** Asks again for what failed, once the server would accept it. */
    fun retry() {
        if (!_state.value.open) return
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
            findVersion?.let { find ->
                val fileId = find()
                if (fileId == null) {
                    listOf(previously, soFar).forEach { fail(it, RecapFailure.Failed(retryAfterSeconds = 0)) }
                    return@launch
                }
                _state.value = _state.value.copy(target = _state.value.target?.copy(fileId = fileId))
                findVersion = null
            }
            val target = _state.value.target ?: return@launch
            val owner = repository.api.captureOwner() ?: return@launch
            RecapFollower(
                read = { repository.api.read(owner, query(target)) },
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
                    if (failure is RecapFailure.AccessLost) {
                        withdraw()
                    } else {
                        listOf(previously, soFar).filter { it.section?.status != RecapState.Ready }.forEach { fail(it, failure) }
                    }
                },
                // So far is the quicker one, and the server writes it first.
            ).follow(listOf(RecapKind.SoFar, RecapKind.Previously))
        }
    }

    private fun receive(read: WatchCompanionRead) {
        val target = _state.value.target ?: return
        // A recap for another episode than the one named must never show.
        if (read.target != null && read.target.contentId != target.contentId) return
        readFile = read.target?.fileId?.toIntOrNull() ?: target.fileId
        dropOutdated(read)
        previously.receive(read.previously, busy = false)
        soFar.receive(read.soFar, soFarBusy)
        if (lastSeason.section == null) lastSeason.receive(read.lastSeason, busy = false)
        _state.value = _state.value.copy(hasLastSeason = read.lastSeason.offersRecap)
        publish()
        followOriginal()
    }

    /**
     * Takes away what [read] says the viewer may not see any more, even from
     * under them: all of it once the library is off, and So far once Play
     * would start before the point it covers. True when anything went.
     */
    private fun dropOutdated(read: WatchCompanionRead): Boolean {
        val resume = read.target?.resumeSeconds ?: 0.0
        fun isPast(point: Int?) = point != null && (read.soFar == null || point > resume)
        val shownIsPast = isPast(soFar.shownUpTo)
        val waitingIsPast = isPast(soFar.latestUpTo)
        if (read.isOff) {
            clearDetails()
            listOf(previously, soFar, lastSeason).forEach { it.clear() }
        }
        if (shownIsPast) soFar.clear() else if (waitingIsPast) soFar.dropWaiting()
        _state.value = _state.value.copy(
            offered = !read.isOff,
            resumeSeconds = resume,
            hasSoFar = read.soFar != null,
        )
        return read.isOff || shownIsPast || waitingIsPast
    }

    /** The viewer has watched some of it since, elsewhere: So far has a point now, which only [load] asks for. */
    private fun WatchCompanionRead.startsSoFar(): Boolean = soFar != null && !_state.value.hasSoFar

    private fun fail(slot: RecapSlot, failure: RecapFailure) {
        if (failure is RecapFailure.AccessLost) return withdraw()
        slot.fail(failure)
        publish()
        val wait = (failure as? RecapFailure.Failed)?.retryAfterSeconds ?: return
        retryTimer?.cancel()
        retryTimer = scope.launch {
            delay(wait * 1_000L)
            listOf(previously, soFar, lastSeason).forEach { it.allowRetry() }
            publish()
        }
    }

    /** The viewer may no longer read this title: its text goes, and the page stops offering it. Play stays. */
    private fun withdraw() {
        stopWork()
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
        val recap = previously.section?.takeIf { it.status == RecapState.Ready }?.bullets ?: return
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
            val answer = earlier(owner, target, file, original = false)
            if (answer.isAccessLost) return@launch withdraw()
            details = answer.episodes ?: return@launch
            publish()
            // The viewer can have opened an episode before its text was here.
            resumeEpisode()
        }
    }

    private fun clearDetails() {
        // An answer still on its way would bring them back.
        listOf(detailsWork, episodeWork, originalWork).forEach { it?.cancel() }
        details = emptyList()
        detailsFor = null
        originalDetails = null
        wantsOriginal = false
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
            lastSeason.open()
            loadLastSeason()
        } else {
            lastSeason.close()
            publish()
        }
    }

    private fun loadLastSeason() {
        if (background || !_state.value.open) return
        groupWork?.cancel()
        publish()
        groupWork = scope.launch {
            // One request at a time: the rest of the timeline goes first.
            work?.join()
            val target = _state.value.target ?: return@launch
            val owner = repository.api.captureOwner() ?: return@launch
            RecapFollower(
                read = { repository.api.read(owner, query(target, openLastSeason = true)) },
                ask = { ask(owner, target, it) },
                onRead = {
                    val startsSoFar = it.startsSoFar()
                    val dropped = dropOutdated(it)
                    lastSeason.receive(it.lastSeason, busy = false)
                    if (dropped || startsSoFar) load() else publish()
                    followOriginal()
                },
                onFailed = { _, failure -> fail(lastSeason, failure) },
                onTranslationFailed = {
                    lastSeason.failTranslation()
                    publish()
                },
                onReadFailed = { fail(lastSeason, it) },
            ).follow(listOf(RecapKind.LastSeason))
        }
    }

    /** The viewer opened an episode. Its events are stored, so this asks only for their translation. */
    fun openEpisode(episodeId: String) {
        openEpisode = episodeId
        // Whatever the last one still wanted, nobody is reading it.
        episodeWork?.cancel()
        val target = _state.value.target ?: return
        val file = readFile ?: return
        if (background || details.firstOrNull { it.episode.id == episodeId }?.needsTranslation() != true) return
        // The text as written needs no translation.
        if (episodeId in refusedEpisodes || wantsOriginal) return
        episodeWork = scope.launch {
            val owner = repository.api.captureOwner() ?: return@launch
            translateEpisode(owner, target, file, episodeId)
        }
    }

    private fun resumeEpisode() {
        openEpisode?.let(::openEpisode)
    }

    private suspend fun translateEpisode(owner: AuthScopeSnapshot, target: CatchMeUpTarget, file: Int, episodeId: String) {
        var accepted = false
        var failures = 0
        while (true) {
            // Read first here too: another viewer can have had it translated since.
            val read = earlier(owner, target, file, original = false)
            if (read.isAccessLost) return withdraw()
            val page = read.episodes
            page?.let {
                details = it
                publish()
            }
            val translation = page?.firstOrNull { it.episode.id == episodeId }?.translation
            when {
                page == null -> if (++failures > RecapFollower.MAX_RETRIES) return refuse(episodeId)
                translation?.status == RecapState.Preparing -> Unit
                translation?.status != RecapState.NotStarted -> return
                accepted -> return refuse(episodeId)
                else -> {
                    val answer = ask(owner, target, RecapKind.Episode, episodeId)
                    if (answer.isAccessLost) return withdraw()
                    if (answer.result is ApiResult.Success) {
                        accepted = true
                    } else if (!answer.isTransient || ++failures > RecapFollower.MAX_RETRIES) {
                        return refuse(episodeId)
                    }
                    delay(RecapFollower.waitMs(answer.retryAfterSeconds, attempt = 0))
                    continue
                }
            }
            delay(if (page == null) RecapFollower.waitMs(read.retryAfterSeconds, failures) else RecapFollower.POLL_MS)
        }
    }

    private fun refuse(episodeId: String) {
        refusedEpisodes += episodeId
        publish()
    }

    private fun RecappedEpisode.needsTranslation(): Boolean =
        translation?.status == RecapState.NotStarted || translation?.status == RecapState.Preparing

    fun closeEpisode() {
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
        if (!original) return resumeEpisode()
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
            val owner = repository.api.captureOwner() ?: return@launch
            val group = _state.value.lastSeasonOpen
            val answer = repository.api.read(owner, query(target, openLastSeason = group, original = true))
            val read = (answer.result as? ApiResult.Success)?.data
            if (answer.isAccessLost) return@launch withdraw()
            if (read == null) {
                wanted.forEach { it.failOriginal() }
                wantsOriginal = false
                publish()
                return@launch resumeEpisode()
            }
            val startsSoFar = read.startsSoFar()
            if (dropOutdated(read)) {
                listOf(previously, soFar, lastSeason).forEach { it.askOriginal(false) }
                wantsOriginal = false
                return@launch load()
            }
            // Text for another point than the one on screen would not go when that point does.
            val soFarMoved = soFar in wanted && read.soFar?.upToSeconds != soFar.shownUpTo
            if (soFarMoved) soFar.failOriginal()
            // Before anything else is waited for: the viewer can end this read, and nothing else would load So far.
            if (startsSoFar || soFarMoved) load()
            if (previously in wanted) previously.receiveOriginal(read.previously)
            if (soFar in wanted && !soFarMoved) soFar.receiveOriginal(read.soFar)
            if (lastSeason in wanted) lastSeason.receiveOriginal(read.lastSeason)
            val file = readFile
            if (file != null && !target.isMovie) {
                val earlier = earlier(owner, target, file, original = true)
                if (earlier.isAccessLost) return@launch withdraw()
                originalDetails = earlier.episodes
            }
            publish()
            // Another recap can have come, or been opened, since this read was sent.
            if (translatedSlots().any { it.asksOriginal && it !in wanted }) readOriginal()
        }
    }

    /** Nothing is asked for in the background. Coming back reads again. */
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
        retry()
        if (wantsOriginal) showOriginal(true)
    }

    private fun stopWork() {
        // A read cut short is read again.
        if (details.isEmpty() || detailsWork?.isActive == true) detailsFor = null
        listOf(work, detailsWork, groupWork, episodeWork, originalWork, retryTimer).forEach { it?.cancel() }
    }

    private suspend fun ask(
        owner: AuthScopeSnapshot,
        target: CatchMeUpTarget,
        kind: RecapKind,
        episodeId: String? = null,
    ): CompanionAnswer<RecapSection> = repository.ask(owner) {
        repository.api.requestRecap(
            owner,
            target.contentId,
            // No attempt and no position: the server uses the profile's own resume point.
            RecapRequest(
                fileId = (readFile ?: target.fileId)?.toString(),
                kind = kind.wire,
                episodeId = episodeId,
                appLanguage = repository.appLanguage(),
            ),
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
            translation = previouslyView.translation ?: soFarView.translation,
        )
    }

    private companion object {
        const val PREVIEW_SETTLE_MS = 400L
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
