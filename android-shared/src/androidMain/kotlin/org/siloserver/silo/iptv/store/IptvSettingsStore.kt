package org.siloserver.silo.iptv.store

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.siloserver.silo.iptv.IptvBufferSize
import org.siloserver.silo.iptv.IptvStreamFormat
import java.security.MessageDigest

private val Context.iptvSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "silo_iptv_settings",
)

data class IptvSettings(
    val userAgent: String = DEFAULT_USER_AGENT,
    val syncOnLaunch: Boolean = true,
    val channelRefreshHours: Int = 12,
    val epgRefreshHours: Int = 12,
    val epgPastDays: Int = 2,
    val epgFutureDays: Int = 3,
    val epgTimeOffsetMinutes: Int = 0,
    val fillMissingGuide: Boolean = false,
    val livePreviewEnabled: Boolean = true,
    val streamFormat: IptvStreamFormat = IptvStreamFormat.MPEG_TS,
    val bufferSize: IptvBufferSize = IptvBufferSize.NORMAL,
    val networkBufferSeconds: Int = 0,
    val autoReconnect: Boolean = true,
    val dvrWindowSeconds: Int = 1800,
    val showStatsHudByDefault: Boolean = false,
    val showChannelLogos: Boolean = true,
    val scrollLongChannelNames: Boolean = true,
    val hideChannelsWithoutGuide: Boolean = false,
    val catchUpEnabled: Boolean = true,
    val lockAdultGroups: Boolean = true,
    val hideLockedChannelsInGuide: Boolean = true,
    val hasParentalPin: Boolean = false,
) {
    companion object {
        const val DEFAULT_USER_AGENT = "Silo/1.0"
        const val MIN_REFRESH_HOURS = 6
        val EPG_REFRESH_CHOICES = listOf(6, 12, 24)
        val CHANNEL_REFRESH_CHOICES = listOf(6, 12, 24, 48, 72)
        val EPG_FUTURE_DAY_CHOICES = listOf(1, 2, 3, 5, 7)
        val NETWORK_BUFFER_CHOICES = listOf(0, 3, 5, 10)
    }
}

class IptvSettingsStore(context: Context) {
    private val dataStore = context.applicationContext.iptvSettingsDataStore

    private object Keys {
        val USER_AGENT = stringPreferencesKey("iptv_user_agent")
        val SYNC_ON_LAUNCH = booleanPreferencesKey("iptv_sync_on_launch")
        val CHANNEL_REFRESH_HOURS = intPreferencesKey("iptv_channel_refresh_hours")
        val EPG_REFRESH_HOURS = intPreferencesKey("iptv_epg_refresh_hours")
        val EPG_PAST_DAYS = intPreferencesKey("iptv_epg_past_days")
        val EPG_FUTURE_DAYS = intPreferencesKey("iptv_epg_future_days")
        val EPG_TIME_OFFSET_MIN = intPreferencesKey("iptv_epg_time_offset_min")
        val FILL_MISSING_GUIDE = booleanPreferencesKey("iptv_fill_missing_guide")
        val LIVE_PREVIEW = booleanPreferencesKey("iptv_live_preview")
        val STREAM_FORMAT = stringPreferencesKey("iptv_stream_format")
        val BUFFER_SIZE = stringPreferencesKey("iptv_buffer_size")
        val NETWORK_BUFFER_SEC = intPreferencesKey("iptv_network_buffer_sec")
        val AUTO_RECONNECT = booleanPreferencesKey("iptv_auto_reconnect")
        val DVR_WINDOW_SEC = intPreferencesKey("iptv_dvr_window_sec")
        val SHOW_STATS_HUD = booleanPreferencesKey("iptv_show_stats_hud")
        val SHOW_LOGOS = booleanPreferencesKey("iptv_show_logos")
        val SCROLL_LONG_NAMES = booleanPreferencesKey("iptv_scroll_long_names")
        val HIDE_NO_GUIDE = booleanPreferencesKey("iptv_hide_no_guide")
        val CATCH_UP_ENABLED = booleanPreferencesKey("iptv_catch_up_enabled")
        val LOCK_ADULT = booleanPreferencesKey("iptv_lock_adult")
        val HIDE_LOCKED = booleanPreferencesKey("iptv_hide_locked")
        val PARENTAL_PIN_HASH = stringPreferencesKey("iptv_parental_pin_hash")
    }

    val settings: Flow<IptvSettings> = dataStore.data.map { p ->
        val rawUa = p[Keys.USER_AGENT]?.trim().orEmpty()
        IptvSettings(
            userAgent = rawUa.ifEmpty { IptvSettings.DEFAULT_USER_AGENT },
            syncOnLaunch = p[Keys.SYNC_ON_LAUNCH] ?: true,
            channelRefreshHours = (p[Keys.CHANNEL_REFRESH_HOURS] ?: 12).coerceAtLeast(IptvSettings.MIN_REFRESH_HOURS),
            epgRefreshHours = (p[Keys.EPG_REFRESH_HOURS] ?: 12).coerceAtLeast(IptvSettings.MIN_REFRESH_HOURS),
            epgPastDays = (p[Keys.EPG_PAST_DAYS] ?: 2).coerceIn(0, 7),
            epgFutureDays = (p[Keys.EPG_FUTURE_DAYS] ?: 3).coerceIn(1, 14),
            epgTimeOffsetMinutes = (p[Keys.EPG_TIME_OFFSET_MIN] ?: 0).coerceIn(-720, 720),
            fillMissingGuide = p[Keys.FILL_MISSING_GUIDE] ?: false,
            livePreviewEnabled = p[Keys.LIVE_PREVIEW] ?: true,
            streamFormat = IptvStreamFormat.fromRaw(p[Keys.STREAM_FORMAT]),
            bufferSize = IptvBufferSize.fromRaw(p[Keys.BUFFER_SIZE]),
            networkBufferSeconds = (p[Keys.NETWORK_BUFFER_SEC] ?: 0).coerceIn(0, 30),
            autoReconnect = p[Keys.AUTO_RECONNECT] ?: true,
            dvrWindowSeconds = (p[Keys.DVR_WINDOW_SEC] ?: 1800).coerceIn(0, 4 * 3600),
            showStatsHudByDefault = p[Keys.SHOW_STATS_HUD] ?: false,
            showChannelLogos = p[Keys.SHOW_LOGOS] ?: true,
            scrollLongChannelNames = p[Keys.SCROLL_LONG_NAMES] ?: true,
            hideChannelsWithoutGuide = p[Keys.HIDE_NO_GUIDE] ?: false,
            catchUpEnabled = p[Keys.CATCH_UP_ENABLED] ?: true,
            lockAdultGroups = p[Keys.LOCK_ADULT] ?: true,
            hideLockedChannelsInGuide = p[Keys.HIDE_LOCKED] ?: true,
            hasParentalPin = !p[Keys.PARENTAL_PIN_HASH].isNullOrBlank(),
        )
    }

    suspend fun current(): IptvSettings = settings.first()

    suspend fun setUserAgent(ua: String) {
        dataStore.edit { it[Keys.USER_AGENT] = ua.trim().ifEmpty { IptvSettings.DEFAULT_USER_AGENT } }
    }

    suspend fun setSyncOnLaunch(enabled: Boolean) {
        dataStore.edit { it[Keys.SYNC_ON_LAUNCH] = enabled }
    }

    suspend fun setChannelRefreshHours(hours: Int) {
        dataStore.edit { it[Keys.CHANNEL_REFRESH_HOURS] = hours.coerceAtLeast(IptvSettings.MIN_REFRESH_HOURS) }
    }

    suspend fun setEpgRefreshHours(hours: Int) {
        dataStore.edit { it[Keys.EPG_REFRESH_HOURS] = hours.coerceAtLeast(IptvSettings.MIN_REFRESH_HOURS) }
    }

    suspend fun setEpgFutureDays(days: Int) {
        dataStore.edit { it[Keys.EPG_FUTURE_DAYS] = days.coerceIn(1, 14) }
    }

    suspend fun setEpgTimeOffsetMinutes(minutes: Int) {
        dataStore.edit { it[Keys.EPG_TIME_OFFSET_MIN] = minutes.coerceIn(-720, 720) }
    }

    suspend fun setFillMissingGuide(enabled: Boolean) {
        dataStore.edit { it[Keys.FILL_MISSING_GUIDE] = enabled }
    }

    suspend fun setLivePreviewEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.LIVE_PREVIEW] = enabled }
    }

    suspend fun setStreamFormat(format: IptvStreamFormat) {
        dataStore.edit { it[Keys.STREAM_FORMAT] = format.extension }
    }

    suspend fun setBufferSize(size: IptvBufferSize) {
        dataStore.edit { it[Keys.BUFFER_SIZE] = size.name }
    }

    suspend fun setNetworkBufferSeconds(seconds: Int) {
        dataStore.edit { it[Keys.NETWORK_BUFFER_SEC] = seconds.coerceIn(0, 30) }
    }

    suspend fun setAutoReconnect(enabled: Boolean) {
        dataStore.edit { it[Keys.AUTO_RECONNECT] = enabled }
    }

    suspend fun setShowStatsHudByDefault(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_STATS_HUD] = enabled }
    }

    suspend fun setShowChannelLogos(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_LOGOS] = enabled }
    }

    suspend fun setScrollLongChannelNames(enabled: Boolean) {
        dataStore.edit { it[Keys.SCROLL_LONG_NAMES] = enabled }
    }

    suspend fun setHideChannelsWithoutGuide(enabled: Boolean) {
        dataStore.edit { it[Keys.HIDE_NO_GUIDE] = enabled }
    }

    suspend fun setCatchUpEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.CATCH_UP_ENABLED] = enabled }
    }

    suspend fun setLockAdultGroups(enabled: Boolean) {
        dataStore.edit { it[Keys.LOCK_ADULT] = enabled }
    }

    suspend fun setHideLockedChannelsInGuide(enabled: Boolean) {
        dataStore.edit { it[Keys.HIDE_LOCKED] = enabled }
    }

    suspend fun setParentalPin(pin: String?) {
        dataStore.edit { prefs ->
            if (pin.isNullOrBlank()) {
                prefs.remove(Keys.PARENTAL_PIN_HASH)
            } else {
                prefs[Keys.PARENTAL_PIN_HASH] = hashPin(pin.trim())
            }
        }
    }

    suspend fun verifyParentalPin(pin: String): Boolean {
        val stored = dataStore.data.first()[Keys.PARENTAL_PIN_HASH]
        if (stored.isNullOrBlank()) return true
        return stored == hashPin(pin.trim())
    }

    private fun hashPin(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("silo-iptv-pin:$pin".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
