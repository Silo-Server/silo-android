package org.siloserver.silo.livetv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvChannelQuery
import org.siloserver.silo.model.livetv.TvCollection
import org.siloserver.silo.model.livetv.TvGroup
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.LiveTvApi
import org.siloserver.silo.network.apiv2.isTvDisabled
import org.siloserver.silo.network.apiv2.isTvNotFound
import org.siloserver.silo.network.map
import org.siloserver.silo.repository.port.canServeCache
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** A channel is remembered once the viewer has stayed on it this long, so zapping writes nothing. */
const val LAST_CHANNEL_DWELL_MS = 5_000L

/** The profile settings Live TV reads and the one it writes. */
interface LiveTvSettings {
    /** Effective values of the given keys, each with the scope it resolved from. */
    suspend fun effective(keys: List<String>): ApiResult<Map<String, EffectiveSettingValue>>

    /** Writes `tv.last_channel` for this profile on this device. */
    suspend fun writeLastChannel(channelId: String): ApiResult<Unit>
}

/**
 * A favorite the profile set on this device. Until its write completes
 * [settledAt] is null and it stands over every answer; after, it stands over
 * the answers requested before that moment ([LiveTvStore.readStamp]).
 */
data class FavoriteMark(val favorite: Boolean, val settledAt: Long?)

/**
 * What the acting profile's channels are sorted into, as last read. The
 * channels themselves are not here: there can be tens of thousands, and each
 * list reads the ones on screen ([ChannelPager]).
 */
data class TvLineup(
    /** The first channel in lineup order; null when the profile has none. */
    val first: TvChannel? = null,
    val channelCount: Int = 0,
    /** The groups of the source's channels, by name. */
    val groups: List<TvGroup> = emptyList(),
    /** The collections the profile is shown. */
    val collections: List<TvCollection> = emptyList(),
    /** Those plus the ones the profile hid itself, for the manage view. */
    val allCollections: List<TvCollection> = emptyList(),
    val loaded: Boolean = false,
    /** The last read failed and nothing is held. */
    val failed: Boolean = false,
)

/**
 * The acting profile's Live TV state: whether it has Live TV at all, its
 * channels and collections, the server's clock, and what the events socket
 * says changed. Guides and tuned channels listen to [guideReloads] and
 * [scheduleChanges] and read through it.
 *
 * Entry points start hidden. A capability answer that says "available" and
 * "allowed" shows them; a failed probe keeps the previous answer; [reset]
 * hides them and drops everything before a server or profile switch can show
 * one profile's channels to the next.
 */
class LiveTvStore(
    private val api: LiveTvApi,
    private val settings: LiveTvSettings,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    /** One collection of the `tv` events channel per call; the store reconnects. */
    private val frames: () -> Flow<String>,
    /** Where the thousands of cells a page of the guide can have are worked through; the caller's own by default. */
    private val parsing: CoroutineContext = EmptyCoroutineContext,
) {
    private val _available = MutableStateFlow(false)
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private val _liveBufferDefault = MutableStateFlow<Int?>(null)

    /** The server's own extra buffer for live channels, or null where the profile has no such choice. */
    val liveBufferDefault: StateFlow<Int?> = _liveBufferDefault.asStateFlow()

    private val _liveChannels = MutableStateFlow(true)

    /** False once the server says it has scheduled channels only. */
    val liveChannels: StateFlow<Boolean> = _liveChannels.asStateFlow()

    /** The server describes a scheduled program by itself ([TvCapabilities.programDetails]). */
    internal var programDetails = false
        private set

    private val _homeRowsAvailable = MutableStateFlow(false)
    val homeRowsAvailable: StateFlow<Boolean> = _homeRowsAvailable.asStateFlow()
    /** A return from the guide may reuse rows only during one uninterrupted grant. */
    private val _homeRowsGeneration = MutableStateFlow(0L)
    val homeRowsGeneration: StateFlow<Long> = _homeRowsGeneration.asStateFlow()

    private fun setHomeRowsAvailable(available: Boolean) {
        if (!available && _homeRowsAvailable.value) _homeRowsGeneration.value++
        _homeRowsAvailable.value = available
    }

    private val _knownUnavailable = MutableStateFlow(false)

    /**
     * The server answered, since the last [reset], that this profile has no
     * Live TV. Open Live TV screens show "not available" on this, never on the
     * default before the first answer or on a failed probe.
     */
    val knownUnavailable: StateFlow<Boolean> = _knownUnavailable.asStateFlow()

    private val _lineup = MutableStateFlow(TvLineup())

    /** The collections, groups and first channel as last read. */
    val lineup: StateFlow<TvLineup> = _lineup.asStateFlow()
    private var readLineupAtMs = 0L

    /** The channels around the last one [channelBeside] was asked about, in lineup order. */
    private var beside: ListPage<TvChannel>? = null
    private val besideReads = Mutex()

    private val _favoriteMarks = MutableStateFlow<Map<String, FavoriteMark>>(emptyMap())

    /**
     * The favorites this profile set here that an answer may not know yet,
     * by channel id. Every list that names a channel (On Now, a guide, the
     * player's channels, the details) lays these over what it read with [withFavorites],
     * so a star is the same wherever it is drawn and never turns back because
     * an answer from before the write arrived after it.
     */
    val favoriteMarks: StateFlow<Map<String, FavoriteMark>> = _favoriteMarks.asStateFlow()

    // Moves when a favorite write completes. A read stamped before that
    // cannot know the write; one stamped after does.
    private var readClock = 0L
    private val favoriteWriteOrder = Mutex()
    private var favoriteWriteCount = 0
    private val pendingFavorites = mutableMapOf<String, MutableMap<Int, Boolean>>()
    private val acceptedFavorites = mutableMapOf<String, FavoriteMark>()

    /** Take before sending a read whose answer names channels; pass it to [withFavorites]. */
    fun readStamp(): Long = readClock

    /** [channel] as the viewer left it: its favorite from the mark an answer stamped [stamp] cannot know. */
    fun withFavorites(channel: TvChannel, stamp: Long): TvChannel {
        val mark = _favoriteMarks.value[channel.id] ?: return channel
        val unknownToAnswer = mark.settledAt == null || stamp < mark.settledAt
        return if (unknownToAnswer && channel.favorite != mark.favorite) channel.copy(favorite = mark.favorite) else channel
    }

    private fun setMark(channelId: String, mark: FavoriteMark?) {
        _favoriteMarks.update { if (mark == null) it - channelId else it + (channelId to mark) }
    }

    private val _clockOffsetMs = MutableStateFlow(0L)

    /** Server time minus this device's clock, from the latest guide or tune answer. */
    val clockOffsetMs: StateFlow<Long> = _clockOffsetMs.asStateFlow()

    private val _timeZone = MutableStateFlow<String?>(null)
    private var zoneRequest = 0L
    private var appliedZoneRequest = 0L

    /**
     * The zone the profile picked (`tv.timezone`), or null while it never
     * picked one. The setting defaults to `UTC`, which no viewer chose, so
     * until then times show in the device's zone; the value's source tells
     * the two apart.
     */
    val chosenTimeZone: StateFlow<String?> = _timeZone.asStateFlow()

    private val _guideReloads = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    /** Guide pages are stale: drop them and read the guides on screen again. */
    val guideReloads: SharedFlow<Unit> = _guideReloads.asSharedFlow()

    private val _scheduleChanges = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)

    /** The schedule may have changed under a tuned channel; true when the lineup changed too. */
    val scheduleChanges: SharedFlow<Boolean> = _scheduleChanges.asSharedFlow()

    private val _clockSteps = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * This device's clock was set while Live TV was in use. Every instant
     * worked out from an earlier answer (the live point, a slot's end, the
     * now-line) is off by the step until the server is asked again.
     */
    val clockSteps: SharedFlow<Unit> = _clockSteps.asSharedFlow()

    /** The platform reports that the device's clock was set. */
    fun deviceClockChanged() {
        _clockSteps.tryEmit(Unit)
    }

    private val _networkReturns = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** This device has a network again, or another one: what failed or hangs is worth asking now. */
    val networkReturns: SharedFlow<Unit> = _networkReturns.asSharedFlow()

    /** The platform reports a network. It may do so on any thread. */
    fun networkReturned() {
        _networkReturns.tryEmit(Unit)
        scope.launch { if (_lineup.value.failed) reloadLineup() }
    }

    private val _endedSessions = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** The ids of this profile's live sessions as the server ends them, on any of its devices. */
    val endedSessions: SharedFlow<String> = _endedSessions.asSharedFlow()

    private var sync = LineupSync(now)

    // Written on reset and read after a request resumes, both on the store's
    // dispatcher: an answer from before a profile switch is dropped.
    private var generation = 0
    internal val profileGeneration: Int get() = generation
    private var capabilityServed = false
    private var capabilityProbe = 0L
    private var retryCapability = false
    private var lineupJob: Job? = null
    private var lineupAgain = false

    /** Bumped when Live TV is found off: a lineup read from before it publishes nothing. */
    private var lineupEpoch = 0

    /** Reads in a row whose lists came from different lineup revisions. */
    private var mixedLineupReads = 0
    private var ownReload: Job? = null
    private var realtimeJob: Job? = null
    private var lastChannel: String? = null
    private var lastChannelKnown = false

    /** Server time now, as far as Live TV answers have shown it. */
    fun serverNow(): Long = now() + _clockOffsetMs.value

    /** Hides Live TV and drops every answer held, before a server or profile switch. */
    fun reset() {
        generation += 1
        capabilityServed = false
        retryCapability = false
        lineupJob?.cancel()
        lineupJob = null
        lineupAgain = false
        ownReload?.cancel()
        ownReload = null
        realtimeJob?.cancel()
        realtimeJob = null
        sync = LineupSync(now)
        lastChannel = null
        lastChannelKnown = false
        _favoriteMarks.value = emptyMap()
        pendingFavorites.clear()
        acceptedFavorites.clear()
        beside = null
        _available.value = false
        _liveBufferDefault.value = null
        _liveChannels.value = true
        programDetails = false
        setHomeRowsAvailable(false)
        _knownUnavailable.value = false
        _lineup.value = TvLineup()
        _clockOffsetMs.value = 0L
        _timeZone.value = null
    }

    /** Reads the capability document; a failed read keeps the previous answer. */
    suspend fun refreshCapability() {
        val asked = generation
        val probe = ++capabilityProbe
        val answer = api.capabilities()
        if (asked != generation || probe != capabilityProbe) return
        retryCapability = answer is ApiResult.NetworkError || (answer is ApiResult.Error && answer.code >= 500)
        when (answer) {
            is ApiResult.Success -> {
                capabilityServed = true
                setAvailable(answer.data.isAvailable)
                _liveBufferDefault.value = answer.data.offeredLiveBuffer
                _liveChannels.value = TvCapabilities.MODE_LIVE in answer.data.supportedModes
                programDetails = answer.data.programDetails
                setHomeRowsAvailable(answer.data.isAvailable && answer.data.homeRows)
            }
            // The server answered: one without TV channels has no such route.
            is ApiResult.Error -> if (answer.code == 404) setAvailable(false)
            is ApiResult.NetworkError -> Unit
        }
    }

    private fun setAvailable(value: Boolean) {
        _knownUnavailable.value = !value
        _available.value = value
        if (!value) {
            _liveBufferDefault.value = null
            setHomeRowsAvailable(false)
            lineupEpoch += 1
            beside = null
            _lineup.value = TvLineup()
        }
    }

    /** A Live TV read answered "turned off": hide the entry now, and ask the capability again. */
    private fun turnedOff() {
        capabilityProbe++
        setAvailable(false)
        scope.launch { quietly { refreshCapability() } }
    }

    /**
     * Follows the `tv` events channel until [reset], reconnecting with a
     * capped backoff. Started by the app while it is in front; a server that
     * never served the capability document is left alone.
     */
    fun connectRealtime(): Job {
        realtimeJob?.cancel()
        val asked = generation
        val job = scope.launch {
            var backoffMs = INITIAL_BACKOFF_MS
            while (asked == generation) {
                if (retryCapability && !capabilityServed) quietly { refreshCapability() }
                if (capabilityServed) {
                    var established = false
                    try {
                        frames().collect { raw ->
                            if (asked != generation) return@collect
                            if (!established) {
                                established = true
                                backoffMs = INITIAL_BACKOFF_MS
                            }
                            decodeTvFrame(raw)?.let { onFrame(it) }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // Falls through to the backoff and reconnect.
                    }
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
        realtimeJob = job
        return job
    }

    fun disconnectRealtime() {
        realtimeJob?.cancel()
        realtimeJob = null
    }

    /** Applies one `tv` frame; public so a test can drive what the socket would. */
    suspend fun onFrame(frame: TvFrame) {
        if (frame.sessionId != null) {
            _endedSessions.tryEmit(frame.sessionId)
            return
        }
        // The reload after an own write is still on its way; it brings the
        // revision this frame has to be compared with.
        ownReload?.join()
        applyEffect(sync.apply(frame))
    }

    private fun applyEffect(effect: TvFrameEffect) {
        if (effect.isNothing) return
        if (effect.refreshCapability) scope.launch { quietly { refreshCapability() } }
        if (effect.reloadLineup) {
            beside = null
            reloadLineup()
        }
        if (effect.reloadGuides) _guideReloads.tryEmit(Unit)
        effect.tunedLineupChanged?.let { _scheduleChanges.tryEmit(it) }
    }

    /** Records the lineup revision an answer carried; a new one reloads lists and guides. */
    fun noteLineupRevision(revision: String) {
        if (!sync.note(revision)) return
        beside = null
        // The reload after an own write is on its way and reads at this
        // revision: the answer that showed it first asks for nothing more.
        if (ownReload?.isActive == true) return
        reloadLineup()
        _guideReloads.tryEmit(Unit)
    }

    fun noteClockOffset(offsetMs: Long) {
        _clockOffsetMs.value = offsetMs
    }

    /** Loads the collections and groups once; later calls return what is held. */
    fun ensureLineup() {
        if (lineupJob != null) return
        val fresh = now() - readLineupAtMs < LINEUP_MAX_AGE_MS
        if (_lineup.value.loaded && fresh) return
        reloadLineup()
    }

    /** Reads the lists again; a read already on its way is kept and one more follows it. */
    fun reloadLineup(): Job {
        lineupJob?.let {
            lineupAgain = true
            return it
        }
        val asked = generation
        val job = scope.launch {
            do {
                lineupAgain = false
                quietly { readLineup(asked) }
            } while (lineupAgain && asked == generation)
            if (asked == generation) lineupJob = null
        }
        if (job.isActive) lineupJob = job
        return job
    }

    private suspend fun readLineup(asked: Int) {
        val epoch = lineupEpoch
        val stamp = readStamp()
        val channels = api.channels(TvChannelQuery(limit = 1))
        if (asked != generation) return
        if (channels.isTvDisabled()) return turnedOff()
        val shown = api.collections(includeHidden = false)
        if (asked != generation) return
        if (shown.isTvDisabled()) return turnedOff()
        val all = api.collections(includeHidden = true)
        if (asked != generation) return
        if (all.isTvDisabled()) return turnedOff()
        val groups = api.groups()
        if (asked != generation) return
        val zoneTicket = ++zoneRequest
        val zone = settings.effective(listOf(SettingKeys.TV_TIMEZONE))
        if (asked != generation) return
        // Live TV was found off while this read was out: its lists are not the lineup now.
        if (epoch != lineupEpoch) return
        if (channels !is ApiResult.Success || shown !is ApiResult.Success || all !is ApiResult.Success) {
            if (!_lineup.value.loaded) _lineup.update { it.copy(failed = true) }
            return
        }
        // The lineup moved between the reads: the lists of one revision beside
        // those of another. What is held stays, and they are read once more;
        // a lineup that never holds still is published as read after a
        // bounded number of tries.
        val held = (groups as? ApiResult.Success)?.data
        val revisions = setOfNotNull(
            channels.data.lineupRevision, shown.data.lineupRevision, all.data.lineupRevision, held?.lineupRevision,
        )
        if (revisions.size > 1 && mixedLineupReads < MAX_MIXED_LINEUP_READS) {
            mixedLineupReads += 1
            lineupAgain = true
            return
        }
        mixedLineupReads = 0
        // The revision is noted without its reload: this read is that reload.
        sync.note(all.data.lineupRevision)
        if (beside?.revision != all.data.lineupRevision) beside = null
        acceptTimeZone(zoneTicket, zone)
        readLineupAtMs = now()
        _lineup.update { before ->
            // A read that broke off does not take away groups that were there before.
            val keepsGroups = held == null || held.cutShort && held.items.size < before.groups.size
            TvLineup(
                first = channels.data.items.firstOrNull()?.let { withFavorites(it, stamp) },
                channelCount = channels.data.position?.total ?: channels.data.items.size,
                // Groups only narrow a list. The rest is not held back for them.
                groups = if (keepsGroups) before.groups else held.items,
                collections = shown.data.items,
                allCollections = all.data.items,
                loaded = true,
            )
        }
    }

    /** One page of the guide: the rows [ask] names, over the hours of [request]. */
    suspend fun guide(request: GuideRequest, ask: ListAsk = ListAsk(0, 1)): ApiResult<ListAnswer<GuideRow>> =
        listed { stamp -> withContext(parsing) { loadGuideRows(request, ask, now, stamp, api::guide) } }

    /** One page of what is on now. */
    suspend fun onNow(filter: ListFilter, ask: ListAsk, backdropWidth: Int?): ApiResult<ListAnswer<OnNowEntry>> =
        listed { stamp ->
            val query = TvOnNowQuery(
                ask.limit, ask.offset, ask.around, filter.collectionId, filter.favoritesOnly, backdropWidth, filter.search, filter.group,
                programKind = filter.kind,
            )
            api.onNow(query).map { it.listAnswer(ask, now(), stamp, byKind = filter.kind != null) }
        }

    private suspend fun <T> listed(read: suspend (stamp: Long) -> ApiResult<ListAnswer<T>>): ApiResult<ListAnswer<T>> {
        val asked = generation
        val answer = guarded { read(readStamp()) }
        if (answer is ApiResult.Success) {
            _clockOffsetMs.value = answer.data.clockOffsetMs
            noteLineupRevision(answer.data.lineupRevision)
        }
        // Two profiles can have one lineup, at one revision, with other favorites: their rows never join.
        return answer.map { it.copy(page = it.page.copy(revision = "$asked|${it.page.revision}")) }
    }

    /**
     * The channel [by] places after [channelId] in lineup order (before it
     * when negative), going round at the ends. Only the channels nearby are
     * read, and later steps among them are answered at once, so quick presses
     * of a remote can each step from the last target. A channel that is not in
     * the list, as one the profile hid, steps to the first or the last one.
     * Null when there is no other channel or it could not be read.
     */
    suspend fun channelBeside(channelId: String, by: Int): TvChannel? = besideReads.withLock {
        val asked = generation
        repeat(BESIDE_TRIES) {
            var page = beside?.takeIf { held -> held.items.any { it.id == channelId } }
            if (page == null) {
                val answer = channelPage(TvChannelQuery(LIST_PAGE, around = channelId))
                page = when {
                    answer is ApiResult.Success -> answer.data
                    !answer.isTvNotFound() -> return null
                    else -> null
                }
            }
            if (asked != generation) return null
            val index = page?.items?.indexOfFirst { it.id == channelId } ?: -1
            val total = page?.total ?: (channelPage(TvChannelQuery(1)) as? ApiResult.Success)?.data?.total ?: return null
            if (total == 0 || index >= 0 && total == 1) return null
            val target = when {
                index >= 0 -> (page!!.offset + index + by).mod(total)
                by > 0 -> 0
                else -> total - 1
            }
            val held = page?.items?.getOrNull(target - page.offset)
            if (held != null) {
                beside = page
                return held
            }
            val there = channelPage(TvChannelQuery(LIST_PAGE, offset = (target - LIST_PAGE / 2).coerceAtLeast(0)))
            if (asked != generation || there !is ApiResult.Success) return null
            if (page == null || page.revision == there.data.revision) {
                beside = there.data
                return there.data.items.getOrNull(target - there.data.offset)
            }
            // The lineup changed between the two pages, so that place may hold another channel: count again.
            beside = null
        }
        null
    }

    private suspend fun channelPage(query: TvChannelQuery): ApiResult<ListPage<TvChannel>> {
        val stamp = readStamp()
        return guarded { api.channels(query) }.map { page ->
            noteLineupRevision(page.lineupRevision)
            val offset = page.position?.offset ?: query.offset
            ListPage(
                offset, page.position?.total ?: (offset + page.items.size),
                page.items.map { withFavorites(it, stamp) }, page.lineupRevision,
            )
        }
    }

    /** A slower Home read must not overwrite a newer guide setting, or vice versa. */
    private fun acceptTimeZone(ticket: Long, zone: ApiResult<Map<String, EffectiveSettingValue>>) {
        if (ticket <= appliedZoneRequest || zone !is ApiResult.Success) return
        appliedZoneRequest = ticket
        _timeZone.value = zone.data[SettingKeys.TV_TIMEZONE]
            ?.takeIf { it.source != EffectiveSettingValue.SOURCE_DEFAULT }
            ?.let { (it.value as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Read only explicitly placed rows, one bounded page each. Never broaden an invalid filter to All.
     * [held] is what Home shows: a row that cannot be read just now stays as it is there.
     */
    suspend fun homeRows(held: List<LiveTvHomeRow> = emptyList()): LiveTvHomeAnswer {
        val none = LiveTvHomeAnswer(emptyList())
        if (!homeRowsAvailable.value) return none
        val asked = homeRowsGeneration.value
        val placed = guarded { api.homeRows() }
        if (asked != homeRowsGeneration.value) return none
        if (placed.canServeCache()) return LiveTvHomeAnswer(held, failed = true)
        val layout = (placed as? ApiResult.Success)?.data ?: return none
        // Home often arrives before the guide. Resolve the profile clock without loading the lineup.
        val ticket = ++zoneRequest
        val zone = settings.effective(listOf(SettingKeys.TV_TIMEZONE))
        if (asked != homeRowsGeneration.value) return none
        acceptTimeZone(ticket, zone)
        val result = mutableListOf<LiveTvHomeRow>()
        var failed = false
        for (row in layout.items) {
            if (!row.available || row.hidden || row.itemLimit < 1) continue
            val query = TvOnNowQuery(limit = row.itemLimit.coerceAtMost(50), backdropWidth = 640)
            val filtered = when (row.source) {
                "favorites" -> query.copy(favoritesOnly = true)
                "collection" -> query.copy(collectionId = row.collectionId?.takeIf { it.isNotBlank() } ?: continue)
                "group" -> query.copy(group = row.group?.takeIf { it.isNotBlank() } ?: continue)
                else -> continue
            }
            if (asked != homeRowsGeneration.value) return none
            val read = guarded { api.onNow(filtered) }
            if (read.canServeCache()) {
                failed = true
                held.firstOrNull { it.row.id == row.id }?.let { result += it.copy(row = row) }
            }
            val page = (read as? ApiResult.Success)?.data ?: continue
            val onNow = page.homePreview(filtered.limit, now())
            if (onNow.items.isNotEmpty()) result += LiveTvHomeRow(row, onNow)
        }
        return if (asked == homeRowsGeneration.value) LiveTvHomeAnswer(result, failed) else none
    }

    /** What one channel shows, also one the profile unlisted, and with [upcoming] as many programs after that ([OnNowEntry.following]). */
    suspend fun onNow(channelId: String, backdropWidth: Int? = null, upcoming: Int? = null): ApiResult<OnNow> {
        val stamp = readStamp()
        val query = TvOnNowQuery(limit = 1, channelId = channelId, backdropWidth = backdropWidth, upcoming = upcoming)
        return guarded { api.onNow(query) }.map { page ->
            page.onNow(now(), stamp).also {
                _clockOffsetMs.value = it.clockOffsetMs
                noteLineupRevision(it.lineupRevision)
            }
        }
    }

    /** One channel's row from [startMs] to [endMs], also for a channel the profile unlisted. */
    suspend fun channelRow(channelId: String, startMs: Long, endMs: Long): ApiResult<ListAnswer<GuideRow>> =
        guide(GuideRequest(startMs, endMs, channelId = channelId))

    /** A program with all that is known of it, and `media_item_id`, the catalog item its slot plays. */
    suspend fun program(programId: String, backdropWidth: Int? = null): ApiResult<TvProgram> =
        guarded { api.program(programId, backdropWidth.takeIf { programDetails }) }

    /** One channel by id, also one the profile hid from its lists. */
    suspend fun channel(channelId: String): ApiResult<TvChannel> = guarded { api.channel(channelId) }

    /** A read whose "turned off" answer hides Live TV, like the guide's and the tune's. */
    private suspend inline fun <T> guarded(read: () -> ApiResult<T>): ApiResult<T> {
        val asked = generation
        val answer = read()
        if (asked != generation) return ApiResult.Error(0, "identity_changed", "The acting profile changed.")
        if (answer.isTvDisabled()) turnedOff()
        return answer
    }

    suspend fun tune(channelId: String): ApiResult<TvTune> {
        val asked = generation
        val answer = api.tune(channelId)
        if (asked != generation) return ApiResult.Error(0, "identity_changed", "The acting profile changed.")
        if (answer.isTvDisabled()) turnedOff()
        if (answer is ApiResult.Success) noteLineupRevision(answer.data.lineupRevision)
        return answer
    }

    /**
     * Marks or unmarks a favorite. The star turns at once and turns back if
     * the server refuses. A 204 moves the profile's lineup revision and ends
     * its guide cursors, so lists and guides are read again, once.
     */
    suspend fun setFavorite(channelId: String, favorite: Boolean): ApiResult<Unit> {
        val asked = generation
        favoriteWriteCount += 1
        val write = favoriteWriteCount
        val pending = pendingFavorites.getOrPut(channelId) { linkedMapOf() }
        pending[write] = favorite
        setMark(channelId, FavoriteMark(favorite, settledAt = null))
        var sent = false
        var answer: ApiResult<Unit>? = null
        try {
            answer = favoriteWriteOrder.withLock {
                if (asked != generation) return ApiResult.Error(0, "identity_changed", "The acting profile changed.")
                sent = true
                api.setFavorite(channelId, favorite)
            }
            if (asked == generation && answer is ApiResult.Success) {
                acceptedFavorites[channelId] = FavoriteMark(favorite, settledAt = ++readClock)
            }
            return answer
        } finally {
            if (asked == generation) {
                pending.remove(write)
                if (pending.isEmpty()) pendingFavorites.remove(channelId)
                val latest = pending.values.lastOrNull()?.let { FavoriteMark(it, settledAt = null) }
                setMark(channelId, latest ?: acceptedFavorites[channelId])
                reconcileWrite(sent, answer)
            }
        }
    }

    /** Hides a collection from the profile's own lists, or shows it again. */
    suspend fun setCollectionHidden(collectionId: String, hidden: Boolean): ApiResult<Unit> {
        val asked = generation
        var answer: ApiResult<Unit>? = null
        try {
            answer = api.setCollectionHidden(collectionId, hidden)
            return answer
        } finally {
            if (asked == generation) reconcileWrite(true, answer)
        }
    }

    // Cancellation or a lost response can arrive after the server committed.
    // Start reconciliation in the store so closing the screen cannot cancel it.
    private suspend fun reconcileWrite(sent: Boolean, answer: ApiResult<Unit>?) {
        if (!sent) return
        if (answer is ApiResult.Success) {
            reloadAfterOwnWrite()
        } else if (answer == null || answer is ApiResult.NetworkError || (answer is ApiResult.Error && answer.code >= 500)) {
            reloadLineup()
            _guideReloads.tryEmit(Unit)
        }
    }

    private suspend fun reloadAfterOwnWrite() {
        sync.ownWriteReloaded()
        val reload = reloadLineup()
        ownReload = reload
        _guideReloads.tryEmit(Unit)
        reload.join()
        if (ownReload === reload) ownReload = null
        sync.ownWriteReloaded()
    }

    /** The channel this device tuned last for the acting profile, or null. */
    suspend fun lastChannel(): String? {
        if (lastChannelKnown) return lastChannel
        val asked = generation
        val answer = settings.effective(listOf(SettingKeys.TV_LAST_CHANNEL))
        if (asked != generation || answer !is ApiResult.Success) return null
        lastChannel = (answer.data[SettingKeys.TV_LAST_CHANNEL]?.value as? JsonPrimitive)
            ?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
        lastChannelKnown = true
        return lastChannel
    }

    /**
     * Remembers [channelId] as this device's last channel. Nothing is written
     * when the setting already holds it. The server stores the id unchecked;
     * reading and tuning the channel decide access each time.
     */
    suspend fun rememberLastChannel(channelId: String) {
        val asked = generation
        // The read also declares this device, which the write needs the server to know.
        if (lastChannel() == channelId || asked != generation) return
        if (!lastChannelKnown) return
        if (settings.writeLastChannel(channelId) is ApiResult.Success && asked == generation) lastChannel = channelId
    }

    private suspend inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A failed read keeps what is held; the next event or visit reads again.
        }
    }

    private companion object {
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L

        /** How often [channelBeside] counts again in a lineup that keeps changing. */
        const val BESIDE_TRIES = 3
        const val MAX_MIXED_LINEUP_READS = 2
        const val LINEUP_MAX_AGE_MS = 60 * 60 * 1000L
    }
}
