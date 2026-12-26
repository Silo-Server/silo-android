package org.siloserver.silo.iptv.repository

import android.content.Context
import io.ktor.client.HttpClient
import org.siloserver.silo.iptv.createIptvKtorClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.siloserver.silo.iptv.IptvAccount
import org.siloserver.silo.iptv.IptvAccountType
import org.siloserver.silo.iptv.IptvAdultDetector
import org.siloserver.silo.iptv.IptvBackupAccount
import org.siloserver.silo.iptv.IptvBackupPayload
import org.siloserver.silo.iptv.IptvCategory
import org.siloserver.silo.iptv.IptvChannel
import org.siloserver.silo.iptv.IptvChannelPrefs
import org.siloserver.silo.iptv.IptvCredentialStore
import org.siloserver.silo.iptv.IptvCustomGroup
import org.siloserver.silo.iptv.IptvGuideTimeline
import org.siloserver.silo.iptv.IptvProgram
import org.siloserver.silo.iptv.IptvReminder
import org.siloserver.silo.iptv.IptvRequestMetric
import org.siloserver.silo.iptv.IptvStreamFormat
import org.siloserver.silo.iptv.M3uParser
import org.siloserver.silo.iptv.XtreamClient
import org.siloserver.silo.iptv.XtreamCredentials
import org.siloserver.silo.iptv.XtreamEndpoint
import org.siloserver.silo.iptv.XtreamResult
import org.siloserver.silo.iptv.db.IptvAccountEntity
import org.siloserver.silo.iptv.db.IptvCategoryEntity
import org.siloserver.silo.iptv.db.IptvChannelEntity
import org.siloserver.silo.iptv.db.IptvChannelPrefsEntity
import org.siloserver.silo.iptv.db.IptvCustomGroupEntity
import org.siloserver.silo.iptv.db.IptvDatabase
import org.siloserver.silo.iptv.db.IptvProgramEntity
import org.siloserver.silo.iptv.db.IptvReminderEntity
import org.siloserver.silo.iptv.db.IptvRequestLogEntity
import org.siloserver.silo.iptv.epg.XmltvStreamParser
import org.siloserver.silo.iptv.store.IptvSettings
import org.siloserver.silo.iptv.store.IptvSettingsStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ResolvedStreamRequest(
    val url: String,
    val headers: Map<String, String>,
    val isLive: Boolean,
    val protocolLabel: String,
    val containerLabel: String,
    val providerLabel: String,
)

data class IptvSyncStatus(
    val syncingAccountIds: Set<String> = emptySet(),
    val statusMessage: String? = null,
)

data class IptvSearchResult(
    val channels: List<IptvChannel>,
    val programs: List<Pair<IptvChannel, IptvProgram>>,
)

/**
 * Polite, crash-safe IPTV repository backed by [IptvDatabase].
 *
 * Enforces the `silo-apple` request budget:
 * - Cold Xtream sync: at most 4 requests (accountInfo, categories, all streams, xmltv).
 * - Warm launch / guide browse: 0 requests (reads local Room store only).
 * - Refresh Now cooldown: 5 minutes per account.
 * - EPG & channel refreshes respect the configured interval (minimum 6h).
 * - Conditional XMLTV GETs via `ETag` / `If-Modified-Since` streamed straight to a temp file.
 */
class IptvRepository(
    private val context: Context,
    private val db: IptvDatabase,
    private val credentialStore: IptvCredentialStore,
    val settingsStore: IptvSettingsStore,
    private val okHttpClient: OkHttpClient = defaultIptvOkHttpClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    @Volatile private var cachedUserAgent: String = IptvSettings.DEFAULT_USER_AGENT

    private val ktorClient: HttpClient by lazy {
        createIptvKtorClient(okHttpClient)
    }

    private val xtreamClient: XtreamClient by lazy {
        XtreamClient(
            httpClient = ktorClient,
            userAgentProvider = { cachedUserAgent },
            onMetric = { metric -> logRequest(metric) },
        )
    }

    private val accountSyncLocks = ConcurrentHashMap<String, Mutex>()
    private val lastManualRefreshMs = ConcurrentHashMap<String, Long>()
    private val shortEpgFetchedAtMs = ConcurrentHashMap<String, Long>()

    private val _syncStatus = MutableStateFlow(IptvSyncStatus())
    val syncStatus: StateFlow<IptvSyncStatus> = _syncStatus.asStateFlow()

    val accounts: Flow<List<IptvAccount>> = db.accountDao().observeAll().map { list ->
        list.map { it.toDomain() }
    }

    val categories: Flow<List<IptvCategory>> = db.categoryDao().observeAll().map { list ->
        list.map { it.toDomain() }
    }

    val channels: Flow<List<IptvChannel>> = db.channelDao().observeAll().map { list ->
        list.map { it.toDomain() }
    }

    val channelPrefs: Flow<Map<String, IptvChannelPrefs>> = db.channelPrefsDao().observeAll().map { list ->
        list.associate { "${it.accountId}|${it.channelKey}" to it.toDomain() }
    }

    val customGroups: Flow<List<IptvCustomGroup>> = db.customGroupDao().observeAll().map { list ->
        list.map { it.toDomain() }
    }

    val reminders: Flow<List<IptvReminder>> = db.reminderDao().observeAll().map { list ->
        list.map { it.toDomain() }
    }

    fun observeRequestsLast24h(): Flow<Int> =
        db.requestLogDao().observeCountSince(clockMs() - IptvGuideTimeline.DAY_MS)

    // --- Account management ---

    suspend fun addXtreamAccount(
        name: String,
        serverUrl: String,
        username: String,
        password: String,
        customEpgUrl: String? = null,
    ): Result<IptvAccount> = withContext(Dispatchers.IO) {
        val creds = XtreamCredentials.parse(serverUrl, username, password)
            ?: return@withContext Result.failure(IllegalArgumentException("Enter a valid server URL, username, and password."))
        val settings = settingsStore.current()
        cachedUserAgent = settings.userAgent

        val accountId = UUID.randomUUID().toString()
        val infoResult = xtreamClient.getAccountInfo(accountId, creds)
        val info = when (infoResult) {
            is XtreamResult.Success -> infoResult.data
            is XtreamResult.Error -> return@withContext Result.failure(IllegalStateException(infoResult.message))
        }
        if (!info.isAuthenticated) {
            return@withContext Result.failure(
                IllegalStateException("Provider rejected credentials (status: ${info.status ?: "inactive"})."),
            )
        }

        val now = clockMs()
        val entity = IptvAccountEntity(
            id = accountId,
            name = name.trim().ifEmpty { creds.serverOrigin.removePrefix("http://").removePrefix("https://") },
            type = IptvAccountType.XTREAM.name,
            serverUrl = creds.serverOrigin,
            epgUrl = customEpgUrl?.trim()?.takeIf { it.isNotEmpty() },
            username = creds.username,
            status = info.status ?: "Active",
            expiresAtEpochMs = info.expiresAtEpochMs,
            activeConnections = info.activeConnections,
            maxConnections = info.maxConnections,
            serverTimeZone = info.serverTimeZone,
            isTrial = info.isTrial,
            createdAtMs = now,
        )
        credentialStore.setPassword(accountId, creds.password)
        db.accountDao().upsert(entity)
        syncAccountInternal(accountId, force = true, skipAccountInfo = true)
        Result.success(db.accountDao().getById(accountId)?.toDomain() ?: entity.toDomain())
    }

    suspend fun addM3uAccount(
        name: String,
        playlistUrl: String,
        epgUrl: String? = null,
    ): Result<IptvAccount> = withContext(Dispatchers.IO) {
        val trimmedUrl = playlistUrl.trim()
        if (!trimmedUrl.startsWith("http://", true) && !trimmedUrl.startsWith("https://", true)) {
            return@withContext Result.failure(IllegalArgumentException("Playlist URL must start with http:// or https://"))
        }
        val accountId = UUID.randomUUID().toString()
        val now = clockMs()
        val entity = IptvAccountEntity(
            id = accountId,
            name = name.trim().ifEmpty { "M3U Playlist" },
            type = IptvAccountType.M3U.name,
            serverUrl = trimmedUrl,
            epgUrl = epgUrl?.trim()?.takeIf { it.isNotEmpty() },
            status = "Active",
            createdAtMs = now,
        )
        db.accountDao().upsert(entity)
        val syncResult = syncAccountInternal(accountId, force = true, skipAccountInfo = false)
        if (syncResult.isFailure) {
            db.accountDao().deleteById(accountId)
            return@withContext Result.failure(syncResult.exceptionOrNull() ?: IllegalStateException("Failed to fetch M3U playlist"))
        }
        Result.success(db.accountDao().getById(accountId)?.toDomain() ?: entity.toDomain())
    }

    suspend fun updateAccount(
        accountId: String,
        name: String,
        serverUrl: String,
        username: String? = null,
        password: String? = null,
        epgUrl: String? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val existing = db.accountDao().getById(accountId)
            ?: return@withContext Result.failure(IllegalArgumentException("Account not found"))
        val updatedUrl = if (existing.type == IptvAccountType.XTREAM.name) {
            val pw = password?.takeIf { it.isNotEmpty() } ?: credentialStore.getPassword(accountId).orEmpty()
            val creds = XtreamCredentials.parse(serverUrl, username ?: existing.username.orEmpty(), pw)
                ?: return@withContext Result.failure(IllegalArgumentException("Invalid Xtream details"))
            credentialStore.setPassword(accountId, creds.password)
            creds.serverOrigin
        } else {
            serverUrl.trim()
        }
        db.accountDao().upsert(
            existing.copy(
                name = name.trim().ifEmpty { existing.name },
                serverUrl = updatedUrl,
                username = username?.trim() ?: existing.username,
                epgUrl = epgUrl?.trim()?.takeIf { it.isNotEmpty() },
                lastError = null,
            ),
        )
        Result.success(Unit)
    }

    suspend fun removeAccount(accountId: String) = withContext(Dispatchers.IO) {
        credentialStore.removePassword(accountId)
        db.programDao().deleteByAccount(accountId)
        db.channelDao().deleteByAccount(accountId)
        db.categoryDao().deleteByAccount(accountId)
        db.channelPrefsDao().deleteByAccount(accountId)
        db.requestLogDao().deleteByAccount(accountId)
        db.accountDao().deleteById(accountId)
        lastManualRefreshMs.remove(accountId)
    }

    // --- Polite Sync Engine ---

    /**
     * Called on launch or periodic WorkManager tick: makes **0 requests** if
     * cached channels and EPG are still inside their refresh intervals.
     */
    suspend fun syncIfDue() = withContext(Dispatchers.IO) {
        val settings = settingsStore.current()
        if (!settings.syncOnLaunch) return@withContext
        val allAccounts = db.accountDao().getAll().filter { it.enabled }
        for (acc in allAccounts) {
            syncAccountInternal(acc.id, force = false, skipAccountInfo = false)
        }
    }

    fun canManualRefresh(accountId: String): Boolean {
        val last = lastManualRefreshMs[accountId] ?: return true
        return clockMs() - last >= MANUAL_REFRESH_COOLDOWN_MS
    }

    suspend fun refreshAccountNow(accountId: String, ignoreCooldown: Boolean = false): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (!ignoreCooldown && !canManualRefresh(accountId)) {
                return@withContext Result.failure(IllegalStateException("Updated just now — wait a few minutes before refreshing again."))
            }
            lastManualRefreshMs[accountId] = clockMs()
            syncAccountInternal(accountId, force = true, skipAccountInfo = false)
        }

    suspend fun refreshEpgOnlyNow(accountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val lock = accountSyncLocks.computeIfAbsent(accountId) { Mutex() }
        lock.withLock {
            val acc = db.accountDao().getById(accountId)
                ?: return@withLock Result.failure(IllegalArgumentException("Account not found"))
            val settings = settingsStore.current()
            cachedUserAgent = settings.userAgent
            setSyncing(accountId, true, "Updating TV Guide…")
            try {
                syncEpgForAccount(acc, settings, force = true)
                Result.success(Unit)
            } catch (e: Exception) {
                db.accountDao().setLastError(accountId, e.message)
                Result.failure(e)
            } finally {
                setSyncing(accountId, false, null)
            }
        }
    }

    private suspend fun syncAccountInternal(
        accountId: String,
        force: Boolean,
        skipAccountInfo: Boolean,
    ): Result<Unit> {
        val lock = accountSyncLocks.computeIfAbsent(accountId) { Mutex() }
        return lock.withLock {
            val acc = db.accountDao().getById(accountId)
                ?: return@withLock Result.failure(IllegalArgumentException("Account not found"))
            val settings = settingsStore.current()
            cachedUserAgent = settings.userAgent

            val now = clockMs()
            val channelRefreshMs = settings.channelRefreshHours.coerceAtLeast(IptvSettings.MIN_REFRESH_HOURS) * 3_600_000L
            val epgRefreshMs = settings.epgRefreshHours.coerceAtLeast(IptvSettings.MIN_REFRESH_HOURS) * 3_600_000L

            val channelsDue = force ||
                acc.lastChannelSyncMs == null ||
                (now - acc.lastChannelSyncMs) >= channelRefreshMs
            val maxEnd = db.programDao().maxProgramEndMs(accountId)
            val epgRunningOut = maxEnd == null || (maxEnd - now) < IptvGuideTimeline.DAY_MS
            val epgDue = force ||
                acc.lastEpgSyncMs == null ||
                (now - acc.lastEpgSyncMs) >= epgRefreshMs ||
                epgRunningOut

            if (!channelsDue && !epgDue) {
                return@withLock Result.success(Unit)
            }

            setSyncing(accountId, true, "Syncing ${acc.name}…")
            try {
                var latestAcc = acc
                if (channelsDue) {
                    latestAcc = when (IptvAccountType.valueOf(acc.type)) {
                        IptvAccountType.XTREAM -> syncXtreamChannels(acc, skipAccountInfo)
                        IptvAccountType.M3U -> syncM3uChannels(acc)
                    }
                }
                if (epgDue) {
                    setSyncing(accountId, true, "Updating TV Guide for ${latestAcc.name}…")
                    syncEpgForAccount(latestAcc, settings, force)
                }
                // Prune old request logs (> 7 days) and expired reminders
                db.requestLogDao().pruneBefore(now - 7L * IptvGuideTimeline.DAY_MS)
                db.reminderDao().pruneEndedBefore(now)
                Result.success(Unit)
            } catch (e: Exception) {
                db.accountDao().setLastError(accountId, e.message ?: "Sync failed")
                Result.failure(e)
            } finally {
                setSyncing(accountId, false, null)
            }
        }
    }

    private suspend fun syncXtreamChannels(
        account: IptvAccountEntity,
        skipAccountInfo: Boolean,
    ): IptvAccountEntity {
        val creds = credentialsFor(account)
            ?: throw IllegalStateException("Missing credentials for ${account.name}")

        var updated = account
        if (!skipAccountInfo) {
            when (val infoRes = xtreamClient.getAccountInfo(account.id, creds)) {
                is XtreamResult.Success -> {
                    val info = infoRes.data
                    updated = updated.copy(
                        status = info.status ?: updated.status,
                        expiresAtEpochMs = info.expiresAtEpochMs ?: updated.expiresAtEpochMs,
                        activeConnections = info.activeConnections,
                        maxConnections = info.maxConnections ?: updated.maxConnections,
                        serverTimeZone = info.serverTimeZone ?: updated.serverTimeZone,
                        isTrial = info.isTrial,
                    )
                }
                is XtreamResult.Error -> throw IllegalStateException(infoRes.message)
            }
        }

        val catRes = xtreamClient.getLiveCategories(account.id, creds)
        val rawCategories = when (catRes) {
            is XtreamResult.Success -> catRes.data
            is XtreamResult.Error -> throw IllegalStateException(catRes.message)
        }
        val streamRes = xtreamClient.getLiveStreams(account.id, creds, categoryId = null)
        val rawStreams = when (streamRes) {
            is XtreamResult.Success -> streamRes.data
            is XtreamResult.Error -> throw IllegalStateException(streamRes.message)
        }

        val categoryEntities = rawCategories.mapIndexed { idx, cat ->
            val adult = IptvAdultDetector.isLikelyAdult(cat.name)
            IptvCategoryEntity(
                accountId = account.id,
                categoryId = cat.id,
                name = cat.name,
                sortOrder = idx,
                isAdult = adult,
                isLocked = adult,
            )
        }
        val adultCatIds = categoryEntities.filter { it.isAdult }.mapTo(HashSet()) { it.categoryId }

        val channelEntities = rawStreams.mapIndexed { idx, st ->
            val catId = st.categoryId ?: "uncategorized"
            IptvChannelEntity(
                accountId = account.id,
                channelKey = "xt:${st.streamId}",
                streamId = st.streamId,
                number = st.number,
                name = st.name,
                categoryId = catId,
                streamUrl = null,
                logoUrl = st.iconUrl,
                epgChannelId = st.epgChannelId,
                hasArchive = st.hasArchive,
                archiveDays = st.archiveDays,
                isAdult = st.isAdult || catId in adultCatIds || IptvAdultDetector.isLikelyAdult(st.name),
                sortOrder = idx,
            )
        }

        db.categoryDao().replaceForAccount(account.id, categoryEntities)
        db.channelDao().replaceForAccount(account.id, channelEntities)

        val now = clockMs()
        updated = updated.copy(lastChannelSyncMs = now, lastError = null)
        db.accountDao().upsert(updated)
        return updated
    }

    private suspend fun syncM3uChannels(account: IptvAccountEntity): IptvAccountEntity {
        val started = clockMs()
        val request = Request.Builder()
            .url(account.serverUrl)
            .header("User-Agent", cachedUserAgent)
            .header("Accept-Encoding", "gzip")
            .build()

        val tempFile = File.createTempFile("iptv_m3u_", ".m3u", context.cacheDir)
        try {
            okHttpClient.newCall(request).execute().use { response ->
                val code = response.code
                val body = response.body
                if (code !in 200..299 || body == null) {
                    logRequest(IptvRequestMetric(account.id, "m3u_playlist", code, 0L, clockMs() - started, "HTTP $code"))
                    throw IllegalStateException("M3U playlist returned HTTP $code")
                }
                var bytes = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        bytes = input.copyTo(output, bufferSize = 32 * 1024)
                    }
                }
                logRequest(IptvRequestMetric(account.id, "m3u_playlist", code, bytes, clockMs() - started))
            }

            val parsed = FileInputStream(tempFile).bufferedReader(Charsets.UTF_8).use { reader ->
                M3uParser.parse(reader)
            }

            val groupMap = LinkedHashMap<String, String>()
            val categoryEntities = mutableListOf<IptvCategoryEntity>()
            val channelEntities = parsed.channels.mapIndexed { idx, ch ->
                val catId = groupMap.getOrPut(ch.groupName) {
                    val id = "grp_${stableHash(ch.groupName)}"
                    val adult = IptvAdultDetector.isLikelyAdult(ch.groupName)
                    categoryEntities.add(
                        IptvCategoryEntity(
                            accountId = account.id,
                            categoryId = id,
                            name = ch.groupName,
                            sortOrder = categoryEntities.size,
                            isAdult = adult,
                            isLocked = adult,
                        ),
                    )
                    id
                }
                val adult = IptvAdultDetector.isLikelyAdult(ch.groupName) || IptvAdultDetector.isLikelyAdult(ch.name)
                IptvChannelEntity(
                    accountId = account.id,
                    channelKey = "m3u:${stableHash(ch.streamUrl)}",
                    streamId = idx + 1,
                    number = ch.number,
                    name = ch.name,
                    categoryId = catId,
                    streamUrl = ch.streamUrl,
                    logoUrl = ch.logoUrl,
                    epgChannelId = ch.epgChannelId,
                    hasArchive = ch.hasArchive,
                    archiveDays = ch.archiveDays,
                    isAdult = adult,
                    userAgent = ch.userAgent,
                    referrer = ch.referrer,
                    sortOrder = idx,
                )
            }

            db.categoryDao().replaceForAccount(account.id, categoryEntities)
            db.channelDao().replaceForAccount(account.id, channelEntities)

            val now = clockMs()
            val updated = account.copy(
                epgUrl = account.epgUrl ?: parsed.epgUrl,
                lastChannelSyncMs = now,
                lastError = null,
            )
            db.accountDao().upsert(updated)
            return updated
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun syncEpgForAccount(
        account: IptvAccountEntity,
        settings: IptvSettings,
        force: Boolean,
    ) {
        val xmltvUrl = account.epgUrl?.takeIf { it.isNotBlank() } ?: run {
            if (account.type == IptvAccountType.XTREAM.name) {
                val creds = credentialsFor(account) ?: return
                XtreamEndpoint.Xmltv.buildUrl(creds)
            } else {
                return // M3U without an XMLTV URL
            }
        }

        val allowedIds = db.channelDao().getEpgChannelIds(account.id).toSet()
        if (allowedIds.isEmpty()) return

        val started = clockMs()
        val reqBuilder = Request.Builder()
            .url(xmltvUrl)
            .header("User-Agent", cachedUserAgent)
            .header("Accept-Encoding", "gzip")
        if (!force) {
            account.epgEtag?.let { reqBuilder.header("If-None-Match", it) }
            account.epgLastModified?.let { reqBuilder.header("If-Modified-Since", it) }
        }

        val tempFile = File.createTempFile("iptv_epg_", ".xml", context.cacheDir)
        var newEtag: String? = account.epgEtag
        var newLastModified: String? = account.epgLastModified
        try {
            val notModified = okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                val code = response.code
                if (code == 304) {
                    logRequest(IptvRequestMetric(account.id, "xmltv.php", 304, 0L, clockMs() - started))
                    true
                } else {
                    val body = response.body
                    if (code !in 200..299 || body == null) {
                        logRequest(IptvRequestMetric(account.id, "xmltv.php", code, 0L, clockMs() - started, "HTTP $code"))
                        throw IllegalStateException("XMLTV returned HTTP $code")
                    }
                    newEtag = response.header("ETag") ?: newEtag
                    newLastModified = response.header("Last-Modified") ?: newLastModified
                    var bytes = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            bytes = input.copyTo(output, bufferSize = 32 * 1024)
                        }
                    }
                    logRequest(IptvRequestMetric(account.id, "xmltv.php", code, bytes, clockMs() - started))
                    false
                }
            }

            val now = clockMs()
            if (!notModified) {
                val windowStart = now - settings.epgPastDays.toLong() * IptvGuideTimeline.DAY_MS
                val windowEnd = now + settings.epgFutureDays.toLong() * IptvGuideTimeline.DAY_MS
                val offsetMs = settings.epgTimeOffsetMinutes * 60_000L

                db.programDao().pruneEndedBefore(windowStart)
                FileInputStream(tempFile).use { fis ->
                    XmltvStreamParser.parse(
                        inputStream = fis,
                        accountId = account.id,
                        allowedChannelIds = allowedIds,
                        windowStartMs = windowStart,
                        windowEndMs = windowEnd,
                        timeOffsetMs = offsetMs,
                        batchSize = 500,
                    ) { batch ->
                        db.programDao().upsertBatch(batch)
                    }
                }
            }

            val latest = db.accountDao().getById(account.id) ?: account
            db.accountDao().upsert(
                latest.copy(
                    lastEpgSyncMs = now,
                    epgEtag = newEtag,
                    epgLastModified = newLastModified,
                    lastError = null,
                ),
            )
        } finally {
            tempFile.delete()
        }
    }

    /**
     * Single-channel `get_short_epg` fallback (only when Fill Missing Guide is enabled,
     * XMLTV has no rows for the channel, and it hasn't been queried inside the refresh window).
     */
    suspend fun fetchShortEpgFallbackIfNeeded(channel: IptvChannel) = withContext(Dispatchers.IO) {
        val settings = settingsStore.current()
        if (!settings.fillMissingGuide) return@withContext
        val epgId = channel.effectiveEpgKey ?: "stream_${channel.streamId}"
        val cacheKey = "${channel.accountId}|${channel.streamId}"
        val now = clockMs()
        val lastFetch = shortEpgFetchedAtMs[cacheKey]
        if (lastFetch != null && now - lastFetch < settings.epgRefreshHours * 3_600_000L) {
            return@withContext
        }
        val acc = db.accountDao().getById(channel.accountId) ?: return@withContext
        if (acc.type != IptvAccountType.XTREAM.name) return@withContext
        val creds = credentialsFor(acc) ?: return@withContext
        cachedUserAgent = settings.userAgent

        shortEpgFetchedAtMs[cacheKey] = now
        val res = xtreamClient.getShortEpg(acc.id, creds, channel.streamId, limit = 12)
        if (res is XtreamResult.Success && res.data.isNotEmpty()) {
            val offsetMs = settings.epgTimeOffsetMinutes * 60_000L
            val entities = res.data.map { item ->
                IptvProgramEntity(
                    accountId = acc.id,
                    epgChannelId = epgId,
                    startUtcMs = item.startUtcMs + offsetMs,
                    endUtcMs = item.endUtcMs + offsetMs,
                    title = item.title,
                    description = item.description,
                    hasArchive = item.hasArchive,
                )
            }
            db.programDao().upsertBatch(entities)
        }
    }

    // --- Queries (0 network requests) ---

    suspend fun getProgramsForChannels(
        channels: List<IptvChannel>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): Map<String, List<IptvProgram>> = withContext(Dispatchers.IO) {
        val result = HashMap<String, List<IptvProgram>>()
        val byAccount = channels.groupBy { it.accountId }
        for ((accountId, accChannels) in byAccount) {
            val ids = accChannels.mapNotNull { it.effectiveEpgKey ?: "stream_${it.streamId}" }.distinct()
            if (ids.isEmpty()) continue
            val allRows = mutableListOf<IptvProgramEntity>()
            ids.chunked(400).forEach { chunk ->
                allRows.addAll(db.programDao().getProgramsInWindow(accountId, chunk, windowStartMs, windowEndMs))
            }
            val grouped = allRows.groupBy { it.epgChannelId }
            for (ch in accChannels) {
                val key = ch.effectiveEpgKey ?: "stream_${ch.streamId}"
                val progs = grouped[key]?.map { it.toDomain() }
                if (!progs.isNullOrEmpty()) {
                    result["${ch.accountId}|${ch.channelKey}"] = progs
                }
            }
        }
        result
    }

    suspend fun searchGuide(query: String): IptvSearchResult = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext IptvSearchResult(emptyList(), emptyList())
        val matchingChannels = db.channelDao().searchByName(q, limit = 40).map { it.toDomain() }
        val minEnd = clockMs() - 2L * IptvGuideTimeline.DAY_MS
        val matchingProgs = db.programDao().searchPrograms(q, minEndMs = minEnd, limit = 60)

        val allChannelsByAccount = db.accountDao().getAll().associate { acc ->
            acc.id to db.channelDao().getByAccount(acc.id).map { it.toDomain() }
        }
        val channelByEpg = HashMap<Pair<String, String>, IptvChannel>()
        allChannelsByAccount.forEach { (accId, list) ->
            list.forEach { ch ->
                ch.effectiveEpgKey?.let { epgKey -> channelByEpg[accId to epgKey] = ch }
            }
        }
        val pairs = matchingProgs.mapNotNull { prog ->
            val ch = channelByEpg[prog.accountId to prog.epgChannelId] ?: return@mapNotNull null
            ch to prog.toDomain()
        }
        IptvSearchResult(channels = matchingChannels, programs = pairs)
    }

    // --- Stream URL resolution ---

    suspend fun resolveLiveStream(
        channel: IptvChannel,
        formatOverride: IptvStreamFormat? = null,
    ): ResolvedStreamRequest? = withContext(Dispatchers.IO) {
        val acc = db.accountDao().getById(channel.accountId) ?: return@withContext null
        val settings = settingsStore.current()
        val format = formatOverride ?: settings.streamFormat
        val headers = buildMap {
            put("User-Agent", channel.userAgent?.takeIf { it.isNotBlank() } ?: settings.userAgent)
            channel.referrer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
        }

        when (IptvAccountType.valueOf(acc.type)) {
            IptvAccountType.XTREAM -> {
                val creds = credentialsFor(acc) ?: return@withContext null
                val url = XtreamEndpoint.LiveStream(channel.streamId, format).buildUrl(creds)
                ResolvedStreamRequest(
                    url = url,
                    headers = headers,
                    isLive = true,
                    protocolLabel = format.displayLabel,
                    containerLabel = if (format == IptvStreamFormat.HLS) "HLS" else "MPEG-TS",
                    providerLabel = "Xtream Codes",
                )
            }
            IptvAccountType.M3U -> {
                val url = channel.streamUrl ?: return@withContext null
                val isHls = url.contains(".m3u8", ignoreCase = true)
                ResolvedStreamRequest(
                    url = url,
                    headers = headers,
                    isLive = true,
                    protocolLabel = if (isHls) "HLS · .m3u8" else "HTTP Stream",
                    containerLabel = if (isHls) "HLS" else "MPEG-TS",
                    providerLabel = acc.name,
                )
            }
        }
    }

    suspend fun resolveCatchUpStream(
        channel: IptvChannel,
        program: IptvProgram,
    ): ResolvedStreamRequest? = withContext(Dispatchers.IO) {
        val acc = db.accountDao().getById(channel.accountId) ?: return@withContext null
        if (acc.type != IptvAccountType.XTREAM.name || !channel.hasArchive) return@withContext null
        val creds = credentialsFor(acc) ?: return@withContext null
        val settings = settingsStore.current()
        val durationMin = ((program.endUtcMs - program.startUtcMs) / 60_000L).toInt().coerceAtLeast(1)
        val url = XtreamEndpoint.Timeshift(
            streamId = channel.streamId,
            startUtcMs = program.startUtcMs,
            durationMinutes = durationMin,
            serverTimeZoneId = acc.serverTimeZone,
            format = settings.streamFormat,
        ).buildUrl(creds)
        ResolvedStreamRequest(
            url = url,
            headers = mapOf("User-Agent" to (channel.userAgent ?: settings.userAgent)),
            isLive = false,
            protocolLabel = "Catch-up · ${settings.streamFormat.displayLabel}",
            containerLabel = if (settings.streamFormat == IptvStreamFormat.HLS) "HLS" else "MPEG-TS",
            providerLabel = "Xtream Codes",
        )
    }

    // --- Channel/Category Preferences & Reminders ---

    suspend fun toggleFavorite(channel: IptvChannel) = withContext(Dispatchers.IO) {
        val existing = db.channelPrefsDao().get(channel.accountId, channel.channelKey)
        val next = (existing ?: IptvChannelPrefsEntity(channel.accountId, channel.channelKey))
            .copy(isFavorite = !(existing?.isFavorite ?: false))
        db.channelPrefsDao().upsert(next)
    }

    suspend fun setChannelHidden(accountId: String, channelKey: String, hidden: Boolean) = withContext(Dispatchers.IO) {
        val existing = db.channelPrefsDao().get(accountId, channelKey)
        val next = (existing ?: IptvChannelPrefsEntity(accountId, channelKey)).copy(isHidden = hidden)
        db.channelPrefsDao().upsert(next)
    }

    suspend fun markChannelWatched(channel: IptvChannel) = withContext(Dispatchers.IO) {
        val existing = db.channelPrefsDao().get(channel.accountId, channel.channelKey)
        val next = (existing ?: IptvChannelPrefsEntity(channel.accountId, channel.channelKey))
            .copy(lastWatchedAtMs = clockMs())
        db.channelPrefsDao().upsert(next)
    }

    suspend fun setCategoryHidden(accountId: String, categoryId: String, hidden: Boolean) =
        withContext(Dispatchers.IO) {
            db.categoryDao().setHidden(accountId, categoryId, hidden)
        }

    suspend fun setCategoryLocked(accountId: String, categoryId: String, locked: Boolean) =
        withContext(Dispatchers.IO) {
            db.categoryDao().setLocked(accountId, categoryId, locked)
        }

    suspend fun setCategorySortOrder(accountId: String, categoryId: String, sortOrder: Int) =
        withContext(Dispatchers.IO) {
            db.categoryDao().setSortOrder(accountId, categoryId, sortOrder)
        }

    suspend fun addCustomGroup(name: String) = withContext(Dispatchers.IO) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return@withContext
        val existingCount = db.customGroupDao().getAll().size
        db.customGroupDao().upsert(IptvCustomGroupEntity(UUID.randomUUID().toString(), trimmed, existingCount))
    }

    suspend fun deleteCustomGroup(id: String) = withContext(Dispatchers.IO) {
        db.customGroupDao().deleteById(id)
    }

    suspend fun toggleReminder(channel: IptvChannel, program: IptvProgram): Boolean = withContext(Dispatchers.IO) {
        val id = "${channel.accountId}|${channel.channelKey}|${program.startUtcMs}"
        val existing = db.reminderDao().observeAll()
        // Simple idempotent toggle via delete/insert check
        val currentList = db.channelDao().let {
            // Query via direct SQL isn't needed; check if already present by deleting or querying
            id
        }
        // Use helper method below
        val deleted = deleteReminderIfExists(id)
        if (deleted) {
            false
        } else {
            db.reminderDao().upsert(
                IptvReminderEntity(
                    id = currentList,
                    accountId = channel.accountId,
                    channelKey = channel.channelKey,
                    channelName = channel.name,
                    programTitle = program.title,
                    startUtcMs = program.startUtcMs,
                    endUtcMs = program.endUtcMs,
                ),
            )
            true
        }
    }

    private suspend fun deleteReminderIfExists(id: String): Boolean {
        val existingIds = mutableSetOf<String>()
        // Lightweight check using existing DAO
        var existed = false
        db.openHelper.writableDatabase.query("SELECT id FROM iptv_reminders WHERE id = ?", arrayOf(id)).use { c ->
            existed = c.moveToFirst()
        }
        if (existed) db.reminderDao().deleteById(id)
        return existed
    }

    // --- Backup / Restore JSON ---

    suspend fun exportBackupJson(includePasswords: Boolean = false): String = withContext(Dispatchers.IO) {
        val accounts = db.accountDao().getAll().map { acc ->
            IptvBackupAccount(
                id = acc.id,
                name = acc.name,
                type = IptvAccountType.valueOf(acc.type),
                serverUrl = acc.serverUrl,
                epgUrl = acc.epgUrl,
                username = acc.username,
                password = if (includePasswords) credentialStore.getPassword(acc.id) else null,
            )
        }
        val prefs = db.channelPrefsDao().getAll().map { it.toDomain() }
        val groups = db.customGroupDao().getAll().map { it.toDomain() }
        val allCats = db.accountDao().getAll().flatMap { db.categoryDao().getByAccount(it.id) }
        val payload = IptvBackupPayload(
            exportedAtMs = clockMs(),
            accounts = accounts,
            channelPrefs = prefs,
            customGroups = groups,
            hiddenCategoryKeys = allCats.filter { it.isHidden }.map { "${it.accountId}|${it.categoryId}" },
            lockedCategoryKeys = allCats.filter { it.isLocked }.map { "${it.accountId}|${it.categoryId}" },
            categoryOrder = allCats.associate { "${it.accountId}|${it.categoryId}" to it.sortOrder },
        )
        json.encodeToString(payload)
    }

    suspend fun importBackupJson(rawJson: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = json.decodeFromString<IptvBackupPayload>(rawJson)
            payload.accounts.forEach { acc ->
                val entity = IptvAccountEntity(
                    id = acc.id,
                    name = acc.name,
                    type = acc.type.name,
                    serverUrl = acc.serverUrl,
                    epgUrl = acc.epgUrl,
                    username = acc.username,
                    status = "Active",
                    createdAtMs = clockMs(),
                )
                db.accountDao().upsert(entity)
                acc.password?.let { credentialStore.setPassword(acc.id, it) }
            }
            if (payload.channelPrefs.isNotEmpty()) {
                db.channelPrefsDao().upsertAll(
                    payload.channelPrefs.map {
                        IptvChannelPrefsEntity(
                            accountId = it.accountId,
                            channelKey = it.channelKey,
                            isFavorite = it.isFavorite,
                            favoriteOrder = it.favoriteOrder,
                            isHidden = it.isHidden,
                            customNumber = it.customNumber,
                            customGroupId = it.customGroupId,
                            lastWatchedAtMs = it.lastWatchedAtMs,
                        )
                    },
                )
            }
            payload.customGroups.forEach {
                db.customGroupDao().upsert(IptvCustomGroupEntity(it.id, it.name, it.sortOrder))
            }
            payload.accounts.size
        }
    }

    // --- Helpers ---

    private fun credentialsFor(account: IptvAccountEntity): XtreamCredentials? {
        val user = account.username ?: return null
        val pass = credentialStore.getPassword(account.id) ?: return null
        return XtreamCredentials.parse(account.serverUrl, user, pass)
    }

    private suspend fun logRequest(metric: IptvRequestMetric) {
        runCatching {
            db.requestLogDao().insert(
                IptvRequestLogEntity(
                    accountId = metric.accountId,
                    endpointName = metric.endpointName,
                    statusCode = metric.statusCode,
                    bytes = metric.bytes,
                    durationMs = metric.durationMs,
                    timestampMs = clockMs(),
                    errorMessage = metric.errorMessage,
                ),
            )
        }
    }

    private fun setSyncing(accountId: String, syncing: Boolean, message: String?) {
        val cur = _syncStatus.value
        val nextIds = if (syncing) cur.syncingAccountIds + accountId else cur.syncingAccountIds - accountId
        _syncStatus.value = IptvSyncStatus(
            syncingAccountIds = nextIds,
            statusMessage = if (nextIds.isEmpty()) null else message,
        )
    }

    private fun stableHash(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MANUAL_REFRESH_COOLDOWN_MS = 5L * 60L * 1000L

        fun defaultIptvOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}

private fun IptvAccountEntity.toDomain() = IptvAccount(
    id = id,
    name = name,
    type = runCatching { IptvAccountType.valueOf(type) }.getOrDefault(IptvAccountType.XTREAM),
    serverUrl = serverUrl,
    epgUrl = epgUrl,
    username = username,
    status = status,
    expiresAtEpochMs = expiresAtEpochMs,
    activeConnections = activeConnections,
    maxConnections = maxConnections,
    serverTimeZone = serverTimeZone,
    isTrial = isTrial,
    lastChannelSyncMs = lastChannelSyncMs,
    lastEpgSyncMs = lastEpgSyncMs,
    epgEtag = epgEtag,
    epgLastModified = epgLastModified,
    lastError = lastError,
    enabled = enabled,
    createdAtMs = createdAtMs,
)

private fun IptvCategoryEntity.toDomain() = IptvCategory(
    accountId = accountId,
    categoryId = categoryId,
    name = name,
    sortOrder = sortOrder,
    isAdult = isAdult,
    isHidden = isHidden,
    isLocked = isLocked,
)

private fun IptvChannelEntity.toDomain() = IptvChannel(
    accountId = accountId,
    channelKey = channelKey,
    streamId = streamId,
    number = number,
    name = name,
    categoryId = categoryId,
    streamUrl = streamUrl,
    logoUrl = logoUrl,
    epgChannelId = epgChannelId,
    hasArchive = hasArchive,
    archiveDays = archiveDays,
    isAdult = isAdult,
    userAgent = userAgent,
    referrer = referrer,
    sortOrder = sortOrder,
)

private fun IptvProgramEntity.toDomain() = IptvProgram(
    accountId = accountId,
    epgChannelId = epgChannelId,
    startUtcMs = startUtcMs,
    endUtcMs = endUtcMs,
    title = title,
    description = description,
    category = category,
    hasArchive = hasArchive,
)

private fun IptvChannelPrefsEntity.toDomain() = IptvChannelPrefs(
    accountId = accountId,
    channelKey = channelKey,
    isFavorite = isFavorite,
    favoriteOrder = favoriteOrder,
    isHidden = isHidden,
    customNumber = customNumber,
    customGroupId = customGroupId,
    lastWatchedAtMs = lastWatchedAtMs,
)

private fun IptvCustomGroupEntity.toDomain() = IptvCustomGroup(
    id = id,
    name = name,
    sortOrder = sortOrder,
)

private fun IptvReminderEntity.toDomain() = IptvReminder(
    id = id,
    accountId = accountId,
    channelKey = channelKey,
    channelName = channelName,
    programTitle = programTitle,
    startUtcMs = startUtcMs,
    endUtcMs = endUtcMs,
)
