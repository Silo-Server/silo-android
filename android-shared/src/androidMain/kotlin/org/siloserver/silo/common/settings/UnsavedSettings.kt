package org.siloserver.silo.common.settings

import androidx.annotation.StringRes
import org.siloserver.silo.common.R
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SettingKeys

/** One profile's settings changes its server doesn't have. */
data class UnsavedSettings(
    /** Out of automatic retries: kept on this device and sent again at the next chance. */
    val held: Set<String> = emptySet(),
    /** Refused by the server, so not kept. */
    val refused: Set<String> = emptySet(),
) {
    /** The part of this that [page] shows. */
    fun on(page: SettingsPage): UnsavedSettings =
        UnsavedSettings(held.filterTo(mutableSetOf(), page::shows), refused.filterTo(mutableSetOf(), page::shows))
}

/** The settings pages that say when a change on them isn't saved. */
enum class SettingsPage {
    General,
    Appearance,
    Subtitles,

    /** Every other setting the server stores for this device. */
    Playback,
    ;

    fun shows(key: String): Boolean = this == when (key) {
        SettingKeys.CATALOG_METADATA_LANGUAGE -> General
        PlaybackSettingsKeys.ThemeMusicEnabled, PlaybackSettingsKeys.ThemeMusicLoop -> Appearance
        SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE,
        SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE,
        SettingKeys.PLAYBACK_SUBTITLE_MODE,
        SettingKeys.PLAYBACK_SHOW_FORCED_SUBTITLES,
        PlaybackSettingsKeys.SubtitleAppearance,
        PlaybackSettingsKeys.SubtitleBrightness,
        PlaybackSettingsKeys.SubtitleSyncMs,
        -> Subtitles
        else -> Playback
    }

    /** Says that the server refused a change on this page. */
    @get:StringRes
    val refusedMessage: Int
        get() = if (this == Playback) R.string.settings_playback_rejectedChange else R.string.settings_general_posterSyncRefusedTv
}
