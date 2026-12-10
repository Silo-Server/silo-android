package org.siloserver.silo.common.emby

import android.content.Context
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient.Account

/**
 * What the Silo+ server screens ask of a server, answered by Emby, Jellyfin
 * (one API) or Plex. Items always come back in Emby's shape.
 */
object MediaApi {

    enum class Img { POSTER, WIDE, BACKDROP, STILL }

    private const val FIELDS = "&Fields=PrimaryImageAspectRatio,ProductionYear,UserData,SeriesName,MediaSources,CanDelete&EnableImageTypes=Primary,Thumb,Backdrop"

    private fun plex(a: Account) = a.kind == EmbyClient.PLEX

    suspend fun libraries(c: Context, a: Account): List<JSONObject> =
        if (plex(a)) PlexClient.libraries(c, a) else EmbyClient.items(EmbyClient.get(c, a, "/Users/${a.userId}/Views"))

    suspend fun resume(c: Context, a: Account): List<JSONObject> =
        if (plex(a)) PlexClient.resume(c, a) else EmbyClient.items(EmbyClient.get(c, a, "/Users/${a.userId}/Items/Resume?Limit=24&MediaTypes=Video&Recursive=true$FIELDS"))

    /** Next episodes to watch; for one show when [seriesId] is given. Plex folds these into Continue watching. */
    suspend fun nextUp(c: Context, a: Account, seriesId: String? = null): List<JSONObject> = when {
        plex(a) && seriesId == null -> emptyList()
        plex(a) -> PlexClient.nextUp(c, a, seriesId!!)
        seriesId == null -> EmbyClient.items(EmbyClient.get(c, a, "/Shows/NextUp?UserId=${a.userId}&Limit=24$FIELDS"))
        else -> EmbyClient.items(EmbyClient.get(c, a, "/Shows/NextUp?UserId=${a.userId}&SeriesId=$seriesId&Limit=1$FIELDS"))
    }

    suspend fun latest(c: Context, a: Account, libraryId: String): List<JSONObject> =
        if (plex(a)) PlexClient.latest(c, a, libraryId) else EmbyClient.items(EmbyClient.get(c, a, "/Users/${a.userId}/Items/Latest?ParentId=$libraryId&Limit=20$FIELDS"))

    /** One page of a library ([library] true) or a folder. [sort]: name, added, year or rating. */
    suspend fun browse(c: Context, a: Account, parentId: String, library: Boolean, collectionType: String, sort: String, start: Int, limit: Int): Pair<List<JSONObject>, Int> {
        if (plex(a)) return PlexClient.browse(c, a, parentId, library, collectionType, sort, start, limit)
        val types = when (collectionType) {
            "movies" -> "&IncludeItemTypes=Movie&Recursive=true"
            "tvshows" -> "&IncludeItemTypes=Series&Recursive=true"
            "boxsets" -> "&IncludeItemTypes=BoxSet&Recursive=true"
            "musicvideos" -> "&IncludeItemTypes=MusicVideo&Recursive=true"
            else -> ""
        }
        val (by, order) = when (sort) {
            "added" -> "DateCreated" to "Descending"
            "year" -> "ProductionYear,SortName" to "Descending"
            "rating" -> "CommunityRating" to "Descending"
            else -> "SortName" to "Ascending"
        }
        val r = EmbyClient.get(c, a,
            "/Users/${a.userId}/Items?ParentId=$parentId$types&SortBy=$by&SortOrder=$order&StartIndex=$start&Limit=$limit" +
                "&Fields=PrimaryImageAspectRatio,ProductionYear,UserData,CanDelete&EnableImageTypes=Primary,Thumb&ImageTypeLimit=1")
        val list = EmbyClient.items(r)
        return list to r.optInt("TotalRecordCount", start + list.size)
    }

    suspend fun search(c: Context, a: Account, query: String, episodes: Boolean, limit: Int = 40): List<JSONObject> {
        if (plex(a)) return PlexClient.search(c, a, query.trim(), episodes, limit)
        val types = if (episodes) "Movie,Series,Episode,BoxSet,MusicVideo,Video" else "Movie,Series"
        return EmbyClient.items(EmbyClient.get(c, a,
            "/Users/${a.userId}/Items?SearchTerm=${EmbyClient.enc(query.trim())}&Recursive=true&IncludeItemTypes=$types" +
                "&Limit=$limit&Fields=PrimaryImageAspectRatio,ProductionYear,UserData,SeriesName&EnableImageTypes=Primary,Thumb&ImageTypeLimit=1"))
    }

    suspend fun item(c: Context, a: Account, id: String): JSONObject =
        if (plex(a)) PlexClient.item(c, a, id) else EmbyClient.get(c, a, "/Users/${a.userId}/Items/$id")

    suspend fun seasons(c: Context, a: Account, seriesId: String): List<JSONObject> =
        if (plex(a)) PlexClient.children(c, a, seriesId) else EmbyClient.items(EmbyClient.get(c, a, "/Shows/$seriesId/Seasons?UserId=${a.userId}&Fields=UserData"))

    suspend fun episodes(c: Context, a: Account, seriesId: String, seasonId: String): List<JSONObject> =
        if (plex(a)) PlexClient.children(c, a, seasonId)
        else EmbyClient.items(EmbyClient.get(c, a, "/Shows/$seriesId/Episodes?UserId=${a.userId}&SeasonId=$seasonId&Fields=Overview,UserData,MediaSources,CanDelete"))

    suspend fun setPlayed(c: Context, a: Account, id: String, played: Boolean) {
        if (plex(a)) PlexClient.setPlayed(c, a, id, played)
        else EmbyClient.send(c, a, if (played) "POST" else "DELETE", "/Users/${a.userId}/PlayedItems/$id")
    }

    // ---------- deleting from the server ----------

    /**
     * Whether this user may delete [item] from the server. Emby and Jellyfin
     * say so per item (CanDelete, for an administrator or a user allowed to
     * delete in that library); Plex only when the server's owner has turned on
     * Allow media deletion (Settings › Library), and only the owner's account.
     */
    suspend fun canDelete(c: Context, a: Account, item: JSONObject): Boolean =
        if (plex(a)) PlexClient.allowsDeletion(c, a) else item.optBoolean("CanDelete")

    /** Deletes [id] and its files from the server's disk, for everyone. */
    suspend fun delete(c: Context, a: Account, id: String) {
        if (plex(a)) PlexClient.delete(c, a, id) else EmbyClient.send(c, a, "DELETE", "/Items/$id")
    }

    // ---------- favourites, extras and people (Infuse-style title pages) ----------

    /** Whether the server keeps favourites: Emby and Jellyfin do; Plex has no favourites. */
    fun hasFavourites(a: Account) = !plex(a)

    suspend fun favourites(c: Context, a: Account): List<JSONObject> =
        if (plex(a)) emptyList()
        else EmbyClient.items(EmbyClient.get(c, a, "/Users/${a.userId}/Items?Filters=IsFavorite&Recursive=true&IncludeItemTypes=Movie,Series,Episode&SortBy=SortName&Limit=40$FIELDS"))

    suspend fun setFavourite(c: Context, a: Account, id: String, favourite: Boolean) {
        if (plex(a)) return
        EmbyClient.send(c, a, if (favourite) "POST" else "DELETE", "/Users/${a.userId}/FavoriteItems/$id")
    }

    fun isFavourite(item: JSONObject) = item.optJSONObject("UserData")?.optBoolean("IsFavorite") == true

    /** Trailers, featurettes, deleted scenes and other extras kept with the title on the server. */
    suspend fun extras(c: Context, a: Account, id: String): List<JSONObject> {
        if (plex(a)) return PlexClient.extras(c, a, id)
        val trailers = runCatching { EmbyClient.items(EmbyClient.get(c, a, "/Users/${a.userId}/Items/$id/LocalTrailers")) }.getOrDefault(emptyList())
            .onEach { it.put("_extra", "Trailer") }
        val features = runCatching { EmbyClient.items(EmbyClient.get(c, a, "/Users/${a.userId}/Items/$id/SpecialFeatures")) }.getOrDefault(emptyList())
            .onEach { it.put("_extra", extraLabel(it.optString("ExtraType"))) }
        return trailers + features
    }

    private fun extraLabel(t: String) = when (t.lowercase()) {
        "trailer" -> "Trailer"
        "behindthescenes" -> "Behind the scenes"
        "deletedscene" -> "Deleted scene"
        "interview" -> "Interview"
        "scene" -> "Scene"
        "sample" -> "Sample"
        "featurette" -> "Featurette"
        "short" -> "Short"
        "clip" -> "Clip"
        else -> "Extra"
    }

    /** Online trailers (YouTube links) the server found: name and address. */
    fun onlineTrailers(item: JSONObject): List<Pair<String, String>> {
        val arr = item.optJSONArray("RemoteTrailers") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .mapNotNull { t -> t.optString("Url").takeIf { it.startsWith("http") }?.let { (t.optString("Name").ifBlank { "Trailer" }) to it } }
            .distinctBy { it.second }
    }

    /** "Directed by …" and the first few actors, for the title page. */
    fun people(item: JSONObject): Pair<String?, String?> {
        val arr = item.optJSONArray("People") ?: return null to null
        val all = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        val directors = all.filter { it.optString("Type") == "Director" }.map { it.optString("Name") }.filter { it.isNotBlank() }.distinct().take(3)
        val cast = all.filter { it.optString("Type") == "Actor" || it.optString("Type").isBlank() }.mapNotNull { pp ->
            val n = pp.optString("Name").ifBlank { return@mapNotNull null }
            val r = pp.optString("Role")
            if (r.isNotBlank()) "$n ($r)" else n
        }.distinct().take(8)
        return directors.takeIf { it.isNotEmpty() }?.joinToString(", ") to cast.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    // ---------- artwork ----------

    fun image(a: Account, item: JSONObject, want: Img): String? {
        if (plex(a)) {
            val path = when (want) {
                Img.POSTER -> item.optString("_poster")
                Img.WIDE -> item.optString("_wide").ifBlank { item.optString("_backdrop") }
                Img.BACKDROP -> item.optString("_backdrop")
                Img.STILL -> item.optString("_still")
            }
            if (path.isBlank()) return null
            return when (want) {
                Img.POSTER -> PlexClient.image(a, path, 240, 360)
                Img.WIDE, Img.STILL -> PlexClient.image(a, path, 480, 270)
                Img.BACKDROP -> PlexClient.image(a, path, 1280, 720)
            }
        }
        val id = item.optString("Id")
        val type = item.optString("Type")
        val tags = item.optJSONObject("ImageTags")
        val backdrops = item.optJSONArray("BackdropImageTags")
        return when (want) {
            Img.POSTER -> when {
                type == "Episode" && item.optString("SeriesId").isNotEmpty() && item.optString("SeriesPrimaryImageTag").isNotEmpty() ->
                    EmbyClient.imageUrl(a, item.optString("SeriesId"), "Primary", item.optString("SeriesPrimaryImageTag"))
                tags?.has("Primary") == true -> EmbyClient.imageUrl(a, id, "Primary", tags!!.optString("Primary"))
                else -> null
            }
            Img.STILL -> if (tags?.has("Primary") == true) EmbyClient.imageUrl(a, id, "Primary", tags!!.optString("Primary"), 270) else null
            Img.WIDE -> when {
                type == "Episode" && tags?.has("Primary") == true -> EmbyClient.imageUrl(a, id, "Primary", tags!!.optString("Primary"), 270)
                tags?.has("Thumb") == true -> EmbyClient.imageUrl(a, id, "Thumb", tags!!.optString("Thumb"), 270)
                item.optString("ParentThumbItemId").isNotEmpty() -> EmbyClient.imageUrl(a, item.optString("ParentThumbItemId"), "Thumb", item.optString("ParentThumbImageTag"), 270)
                (backdrops?.length() ?: 0) > 0 -> EmbyClient.imageUrl(a, id, "Backdrop", backdrops!!.optString(0), 270)
                item.optString("ParentBackdropItemId").isNotEmpty() -> EmbyClient.imageUrl(a, item.optString("ParentBackdropItemId"), "Backdrop", "", 270)
                else -> null
            }
            Img.BACKDROP -> when {
                (backdrops?.length() ?: 0) > 0 -> EmbyClient.imageUrl(a, id, "Backdrop", "", 720)
                item.optString("ParentBackdropItemId").isNotEmpty() -> EmbyClient.imageUrl(a, item.optString("ParentBackdropItemId"), "Backdrop", "", 720)
                else -> null
            }
        }
    }

    // ---------- versions and playback ----------

    /** The item's versions (files); most items have one. */
    fun versions(item: JSONObject): List<JSONObject> {
        val arr = item.optJSONArray("MediaSources") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    /** A short line describing one version, e.g. "4K · HEVC · HDR · 58.2 GB". */
    fun versionLabel(a: Account, v: JSONObject): String {
        val bits = ArrayList<String>()
        if (plex(a)) {
            val res = v.optString("_res").lowercase()
            if (res.isNotEmpty()) bits += if (res == "4k") "4K" else if (res.all(Char::isDigit)) "${res}p" else res.uppercase()
            v.optString("_vcodec").takeIf { it.isNotBlank() }?.let { bits += it.uppercase() }
            v.optString("_acodec").takeIf { it.isNotBlank() }?.let { bits += it.uppercase() + channels(v.optInt("_channels")) }
        } else {
            v.optString("Name").takeIf { it.isNotBlank() && !it.contains('/') && !it.contains('\\') }?.let { bits += it }
            val streams = v.optJSONArray("MediaStreams")
            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    if (s.optString("Type") == "Video") {
                        val dt = s.optString("DisplayTitle")
                        if (dt.isNotBlank() && bits.none { dt.contains(it, true) }) bits += dt
                        break
                    }
                }
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    if (s.optString("Type") == "Audio") {
                        s.optString("DisplayTitle").takeIf { it.isNotBlank() }?.let { bits += it }
                        break
                    }
                }
            }
        }
        v.optString("Container").substringBefore(',').takeIf { it.isNotBlank() }?.let { bits += it.uppercase() }
        val size = v.optLong("Size")
        if (size > 0) bits += "%.1f GB".format(size / 1_073_741_824.0)
        return bits.distinct().joinToString(" · ").ifBlank { "Version" }
    }

    private fun channels(n: Int) = when (n) {
        0 -> ""
        1 -> " mono"
        2 -> " stereo"
        6 -> " 5.1"
        8 -> " 7.1"
        else -> " ${n}ch"
    }

    fun streamUrl(c: Context, a: Account, item: JSONObject, version: JSONObject): String =
        if (plex(a)) {
            PlexClient.streamUrl(a, version)
        } else {
            EmbyClient.streamUrl(c, a, item.optString("Id"), version.optString("Id").ifBlank { item.optString("Id") }, version.optString("Container"))
        }

    /**
     * Silo+ "Emby / Plex player": the server copies the video and converts the
     * audio to AAC (up to 5.1) over HLS, as the Emby and Plex apps do when a
     * device can't play the audio. Fixes E-AC3, TrueHD and DTS on Fire TV.
     */
    fun convertedUrl(c: Context, a: Account, item: JSONObject, version: JSONObject, versionIndex: Int): String {
        val session = java.util.UUID.randomUUID().toString().replace("-", "")
        val id = item.optString("Id")
        val device = EmbyClient.deviceId(c)
        return if (plex(a)) {
            val profile = "add-transcode-target(type=videoProfile&context=streaming&protocol=hls&container=mpegts&videoCodec=h264,hevc&audioCodec=aac)" +
                "+add-limitation(scope=videoAudioCodec&scopeName=aac&type=upperBound&name=audio.channels&value=6)"
            a.api + "/video/:/transcode/universal/start.m3u8?path=" + EmbyClient.enc("/library/metadata/$id") +
                "&mediaIndex=${versionIndex.coerceAtLeast(0)}&partIndex=0&protocol=hls&fastSeek=1" +
                "&directPlay=0&directStream=1&directStreamAudio=0&videoQuality=100&maxVideoBitrate=200000&videoResolution=3840x2160" +
                "&audioBoost=100&subtitles=none&session=$session&X-Plex-Session-Identifier=$session" +
                "&X-Plex-Client-Identifier=${EmbyClient.enc(device)}&X-Plex-Product=${EmbyClient.enc("Silo+")}&X-Plex-Platform=Android" +
                "&X-Plex-Device=${EmbyClient.enc(android.os.Build.MODEL ?: "Android")}" +
                "&X-Plex-Client-Profile-Extra=${EmbyClient.enc(profile)}&X-Plex-Token=${EmbyClient.enc(a.token)}"
        } else {
            val source = version.optString("Id").ifBlank { id }
            "${a.api}/Videos/$id/master.m3u8?MediaSourceId=${EmbyClient.enc(source)}&DeviceId=${EmbyClient.enc(device)}" +
                "&PlaySessionId=$session&api_key=${EmbyClient.enc(a.token)}" +
                "&VideoCodec=h264,hevc&AudioCodec=aac&AllowVideoStreamCopy=true&AllowAudioStreamCopy=false" +
                "&MaxAudioChannels=6&TranscodingMaxAudioChannels=6&SegmentContainer=ts&BreakOnNonKeyFrames=true"
        }
    }

    /** What the player reports playback to, so resume points and watched marks sync. */
    fun reportSpec(a: Account, item: JSONObject, version: JSONObject): JSONObject =
        if (plex(a)) {
            JSONObject().put("kind", EmbyClient.PLEX).put("api", a.api).put("token", a.token).put("item", item.optString("Id"))
                .put("duration", item.optLong("RunTimeTicks") / 10_000)
        } else {
            EmbyClient.reportSpec(a, item.optString("Id"), version.optString("Id").ifBlank { item.optString("Id") })
        }
}
