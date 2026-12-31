package org.siloserver.silo.model.settings

/**
 * The settings contract revision a device setting needs, for the keys newer
 * than every server this app supports. A server answers a batched read that
 * names a key its contract lacks with 404 for the whole batch, and refuses a
 * write of one as unknown_setting, so these keys are read and sent only once
 * the server's revision is known to include them.
 */
object DeviceSettingRevisions {
    /** Revision that introduced `ui.theme_music_enabled` and `ui.theme_music_loop`. */
    const val THEME_MUSIC = 11

    private val THEME_MUSIC_KEYS = setOf(SettingKeys.UI_THEME_MUSIC_ENABLED, SettingKeys.UI_THEME_MUSIC_LOOP)

    /** Revision that introduced `playback.subtitle_brightness`. */
    const val SUBTITLE_BRIGHTNESS = SubtitleBrightness.MIN_MANIFEST_REVISION

    /** Revision that introduced `playback.next_up_enabled`. */
    const val NEXT_UP_ENABLED = 33

    /** Revision that introduced `tv.live_buffer_seconds`. */
    const val LIVE_BUFFER = 39

    /** Revision that introduced `playback.subtitle_fallback_language`. */
    const val SUBTITLE_FALLBACK_LANGUAGE = 40

    /** The revision [key] needs, or null for a key every supported server stores. */
    fun minimumRevision(key: String): Int? =
        CellularQuality.minimumRevision(key)
            ?: THEME_MUSIC.takeIf { key in THEME_MUSIC_KEYS }
            ?: SUBTITLE_BRIGHTNESS.takeIf { key == SettingKeys.PLAYBACK_SUBTITLE_BRIGHTNESS }
            ?: NEXT_UP_ENABLED.takeIf { key == SettingKeys.PLAYBACK_NEXT_UP_ENABLED }
            ?: LIVE_BUFFER.takeIf { key == SettingKeys.TV_LIVE_BUFFER_SECONDS }
            ?: SUBTITLE_FALLBACK_LANGUAGE.takeIf { key == SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE }
}
