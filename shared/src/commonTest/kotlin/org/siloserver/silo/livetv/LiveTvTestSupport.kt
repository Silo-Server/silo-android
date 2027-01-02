package org.siloserver.silo.livetv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvChannelList
import org.siloserver.silo.model.livetv.TvChannelQuery
import org.siloserver.silo.model.livetv.TvCollection
import org.siloserver.silo.model.livetv.TvCollectionList
import org.siloserver.silo.model.livetv.TvGroup
import org.siloserver.silo.model.livetv.TvGroupList
import org.siloserver.silo.model.livetv.TvGuideCell
import org.siloserver.silo.model.livetv.TvGuidePage
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvHomeRows
import org.siloserver.silo.model.livetv.TvGuideRow
import org.siloserver.silo.model.livetv.TvListPosition
import org.siloserver.silo.model.livetv.TvOnNowItem
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.model.livetv.TvOnNowSlot
import org.siloserver.silo.model.livetv.TvPageInfo
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.LiveTvApi
import org.siloserver.silo.util.formatEpochMillisRfc3339
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

internal val T0 = parseRfc3339ToEpochMillis("2026-01-02T18:04:05.000Z")!!
internal const val MINUTE = 60_000L
internal fun iso(ms: Long) = formatEpochMillisRfc3339(ms)

internal fun program(id: String, startMs: Long = T0, endMs: Long = T0 + MINUTE, mediaItemId: String? = null) =
    TvProgram(id = id, channelId = "ch", startAt = iso(startMs), endAt = iso(endMs), title = id, mediaItemId = mediaItemId)

internal fun onAir(programId: String, fileId: String, slotEndMs: Long, serverNowMs: Long, position: Double = 2045.0) = TvTune(
    status = "on_air",
    serverTime = iso(serverNowMs),
    lineupRevision = "rev",
    fileId = fileId,
    mediaItemId = "item-$programId",
    startPositionSeconds = position,
    slotEndAt = iso(slotEndMs),
    program = program(programId, endMs = slotEndMs),
)

internal fun unavailable(retryAfterSeconds: Int, serverNowMs: Long) = TvTune(
    status = "unavailable",
    serverTime = iso(serverNowMs),
    lineupRevision = "rev",
    retryAfterSeconds = retryAfterSeconds,
)

internal fun notFound(): ApiResult.Error = ApiResult.Error(404, "not_found", "TV channel not found.")
internal fun disabled(): ApiResult.Error = ApiResult.Error(409, "capability_disabled", "TV channels are turned off.")

internal fun tvChannel(id: String, favorite: Boolean = false) = TvChannel(id = id, name = "Channel $id", number = id, favorite = favorite)

internal fun programCell(programId: String, startMs: Long, endMs: Long) =
    TvGuideCell(iso(startMs), iso(endMs), TvGuideCell.STATUS_PROGRAM, program(programId, startMs, endMs))

internal fun gapCell(startMs: Long, endMs: Long) =
    TvGuideCell(iso(startMs), iso(endMs), TvGuideCell.STATUS_UNAVAILABLE)

internal fun guidePage(
    rows: List<TvGuideRow>,
    startMs: Long,
    endMs: Long,
    serverNowMs: Long = T0,
    revision: String = "rev",
) = TvGuidePage(
    items = rows,
    lineupRevision = revision,
    start = iso(startMs),
    end = iso(endMs),
    serverTime = iso(serverNowMs),
)

/** A scripted server: each member is what the next call of its route answers. */
internal class FakeLiveTvApi : LiveTvApi {
    var capability: ApiResult<TvCapabilities> = ApiResult.Success(TvCapabilities("available", true))
    var channelItems = listOf(tvChannel("1"), tvChannel("2"), tvChannel("3"))
    var collectionItems = listOf(TvCollection("col", "Everyone", listOf("1", "2")))
    var revision = "rev"
    var tuneAnswer: (String) -> ApiResult<TvTune> = { notFound() }
    var programAnswer: (String) -> ApiResult<TvProgram> = { ApiResult.Success(program(it, mediaItemId = "item-$it")) }
    var guideAnswer: (TvGuideQuery) -> ApiResult<TvGuidePage> =
        { ApiResult.Success(guidePage(emptyList(), it.startMs, it.endMs, revision = revision)) }
    var onNowAnswer: (TvOnNowQuery) -> ApiResult<TvOnNowPage> =
        { ApiResult.Success(TvOnNowPage(lineupRevision = revision, serverTime = iso(T0))) }
    var failCollections: Boolean? = null

    /** No channel, page or card can be read. */
    var offline = false
    private val noNetwork = ApiResult.NetworkError(IllegalStateException("offline"))
    var capabilityGate: CompletableDeferred<Unit>? = null
    var hideAnswer: ApiResult<Unit> = ApiResult.Success(Unit)
    var favoriteAnswer: ApiResult<Unit> = ApiResult.Success(Unit)
    /** When set, the channel list read waits for it. */
    var channelsGate: CompletableDeferred<Unit>? = null

    /** When set, an on-now or guide answer is held after the server worked it out. */
    var onNowGate: CompletableDeferred<Unit>? = null
    var guideGate: CompletableDeferred<Unit>? = null

    /** When set, a favorite write waits for it. */
    var favoriteGate: CompletableDeferred<Unit>? = null

    /** Runs after a channel list is answered, before the collection reads. */
    var afterChannels: () -> Unit = {}

    val calls = mutableListOf<String>()
    fun count(prefix: String) = calls.count { it.startsWith(prefix) }

    override suspend fun capabilities(): ApiResult<TvCapabilities> = capability.also {
        calls += "capabilities"
        capabilityGate?.await()
    }
    var rows = TvHomeRows()
    override suspend fun homeRows() = (if (offline) noNetwork else ApiResult.Success(rows)).also { calls += "homeRows" }
    override suspend fun channels(query: TvChannelQuery): ApiResult<TvChannelList> {
        calls += "channels"
        channelsGate?.await()
        if (offline) return noNetwork
        val offset = query.around?.let { id ->
            channelItems.indexOfFirst { it.id == id }.also { if (it < 0) return notFound() }
        }?.let { (it - query.limit / 2).coerceAtLeast(0) } ?: query.offset
        val page = channelItems.drop(offset).take(query.limit)
        return ApiResult.Success(TvChannelList(page, revision, position = TvListPosition(offset, channelItems.size))).also { afterChannels() }
    }
    var groupItems = emptyList<TvGroup>()

    /** A later page of the groups could not be read. */
    var groupsCutShort = false
    override suspend fun groups() =
        ApiResult.Success(TvGroupList(groupItems, revision, TvPageInfo(hasMore = groupsCutShort))).also { calls += "groups" }
    override suspend fun channel(channelId: String): ApiResult<TvChannel> {
        calls += "channel $channelId"
        if (offline) return noNetwork
        return channelItems.firstOrNull { it.id == channelId }?.let { ApiResult.Success(it) } ?: notFound()
    }
    override suspend fun collections(includeHidden: Boolean): ApiResult<TvCollectionList> {
        calls += "collections $includeHidden"
        if (failCollections == includeHidden) return ApiResult.Error(409, "capability_disabled", "")
        return ApiResult.Success(TvCollectionList(collectionItems.filter { includeHidden || !it.hidden }, revision))
    }
    override suspend fun guide(query: TvGuideQuery): ApiResult<TvGuidePage> {
        calls += "guide"
        return (if (offline) noNetwork else guideAnswer(query)).also { guideGate?.await() }
    }
    override suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage> {
        calls += "on-now"
        return (if (offline) noNetwork else onNowAnswer(query)).also { onNowGate?.await() }
    }
    override suspend fun program(programId: String, backdropWidth: Int?): ApiResult<TvProgram> = programAnswer(programId).also {
        calls += "program $programId" + backdropWidth?.let { " $it" }.orEmpty()
    }
    override suspend fun tune(channelId: String): ApiResult<TvTune> = tuneAnswer(channelId).also { calls += "tune $channelId" }
    override suspend fun setFavorite(channelId: String, favorite: Boolean): ApiResult<Unit> {
        calls += "favorite $channelId $favorite"
        favoriteGate?.await()
        if (favoriteAnswer is ApiResult.Success) {
            channelItems = channelItems.map { if (it.id == channelId) it.copy(favorite = favorite) else it }
            revision += "+"
        }
        return favoriteAnswer
    }
    override suspend fun setCollectionHidden(collectionId: String, hidden: Boolean): ApiResult<Unit> {
        calls += "hidden $collectionId $hidden"
        collectionItems = collectionItems.map { if (it.id == collectionId) it.copy(hidden = hidden) else it }
        revision += "+"
        return hideAnswer
    }
}

internal class FakeLiveTvSettings : LiveTvSettings {
    var lastChannel: String? = null
    var timezone: String? = null
    var timeZoneGate: CompletableDeferred<Unit>? = null
    val writes = mutableListOf<String>()

    override suspend fun effective(keys: List<String>): ApiResult<Map<String, EffectiveSettingValue>> = ApiResult.Success(
        keys.associateWith { key ->
            when (key) {
                SettingKeys.TV_LAST_CHANNEL -> EffectiveSettingValue(key, lastChannel?.let(::JsonPrimitive) ?: JsonNull)
                SettingKeys.TV_TIMEZONE -> timezone?.let { EffectiveSettingValue(key, JsonPrimitive(it), source = "profile") }
                    ?: EffectiveSettingValue(key, JsonPrimitive("UTC"))
                else -> EffectiveSettingValue(key)
            }
        },
    ).also { if (SettingKeys.TV_TIMEZONE in keys) timeZoneGate?.await() }

    override suspend fun writeLastChannel(channelId: String): ApiResult<Unit> {
        writes += channelId
        lastChannel = channelId
        return ApiResult.Success(Unit)
    }
}

internal val noFrames: () -> Flow<String> = { emptyFlow() }

/** An on-now item whose program runs from [startMs] to [endMs]; with no [programId] the channel has nothing on. */
internal fun onNowItem(channelId: String, programId: String?, startMs: Long = T0 - 10 * MINUTE, endMs: Long = T0 + 20 * MINUTE) =
    TvOnNowItem(
        channel = tvChannel(channelId),
        now = programId?.let { TvOnNowSlot(program(it, startMs, endMs, mediaItemId = "item-$it")) },
    )

internal fun onNowPage(items: List<TvOnNowItem>, serverNowMs: Long = T0, revision: String = "rev") =
    TvOnNowPage(items, lineupRevision = revision, serverTime = iso(serverNowMs))
