package org.siloserver.silo.common.livetv

import org.siloserver.silo.livetv.LiveTvSettings
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvChannelList
import org.siloserver.silo.model.livetv.TvChannelQuery
import org.siloserver.silo.model.livetv.TvCollectionList
import org.siloserver.silo.model.livetv.TvGroupList
import org.siloserver.silo.model.livetv.TvGuidePage
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvHomeRows
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.LiveTvApi

/** A server with Live TV on and one channel; it counts the capability reads. */
internal class LiveTvTestServer : LiveTvApi {
    var capabilityReads = 0
    private val gone = ApiResult.Error(404, "not_found", "Not found.")

    override suspend fun capabilities(): ApiResult<TvCapabilities> {
        capabilityReads++
        return ApiResult.Success(TvCapabilities("available", true))
    }
    override suspend fun homeRows() = ApiResult.Success(TvHomeRows())
    override suspend fun channels(query: TvChannelQuery) = ApiResult.Success(TvChannelList(listOf(TvChannel(id = "1", name = "One")), "rev"))
    override suspend fun groups() = ApiResult.Success(TvGroupList(emptyList(), "rev"))
    var lookup: suspend (String) -> ApiResult<TvChannel> = { gone }
    override suspend fun channel(channelId: String) = lookup(channelId)
    override suspend fun collections(includeHidden: Boolean) = ApiResult.Success(TvCollectionList(emptyList(), "rev"))
    override suspend fun guide(query: TvGuideQuery): ApiResult<TvGuidePage> = gone
    override suspend fun onNow(query: org.siloserver.silo.model.livetv.TvOnNowQuery): ApiResult<org.siloserver.silo.model.livetv.TvOnNowPage> = gone
    override suspend fun program(programId: String, backdropWidth: Int?): ApiResult<TvProgram> = gone
    var tuneAnswer: (String) -> ApiResult<TvTune> = { gone }
    override suspend fun tune(channelId: String) = tuneAnswer(channelId)
    override suspend fun setFavorite(channelId: String, favorite: Boolean): ApiResult<Unit> = gone
    override suspend fun setCollectionHidden(collectionId: String, hidden: Boolean): ApiResult<Unit> = gone
}

internal object NoTvSettings : LiveTvSettings {
    override suspend fun effective(keys: List<String>) = ApiResult.Success(emptyMap<String, EffectiveSettingValue>())
    override suspend fun writeLastChannel(channelId: String) = ApiResult.Success(Unit)
}
