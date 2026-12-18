package org.siloserver.silo.model.settings

/**
 * Combined Next episode behavior backed by `playback.next_up_enabled` (rev 33+)
 * and `playback.auto_play_next`.
 */
enum class NextEpisodeMode {
    AutoPlay,
    Ask,
    Off,
    ;

    val nextUpEnabled: Boolean get() = this != Off
    val autoPlayNext: Boolean get() = this == AutoPlay

    companion object {
        fun from(nextUpEnabled: Boolean, autoPlayNext: Boolean): NextEpisodeMode = when {
            !nextUpEnabled -> Off
            autoPlayNext -> AutoPlay
            else -> Ask
        }
    }
}

/**
 * Combined Theme music behavior backed by `ui.theme_music_enabled` and
 * `ui.theme_music_loop`.
 */
enum class ThemeMusicMode {
    Off,
    Once,
    Loop,
    ;

    val enabled: Boolean get() = this != Off
    val loop: Boolean get() = this == Loop

    companion object {
        fun from(enabled: Boolean, loop: Boolean): ThemeMusicMode = when {
            !enabled -> Off
            loop -> Loop
            else -> Once
        }
    }
}

/**
 * Wire contract & formatting for `catalog.show_advisory_age` (settings
 * manifest revision 10).
 */
object AdvisoryAge {
    const val KEY: String = SettingKeys.CATALOG_SHOW_ADVISORY_AGE
    const val MIN_CONTRACT_REVISION: Int = 10
    private const val SETTINGS_API_VERSION: Int = 1

    fun isSupported(capabilities: SettingsContractCapabilities): Boolean =
        capabilities.apiVersion == SETTINGS_API_VERSION &&
            capabilities.manifestRevision >= MIN_CONTRACT_REVISION &&
            capabilities.supportsBatchedEffective

    /**
     * Format the advisory age badge label for detail heroes, matching Apple
     * (`Common Sense 13+`, `MDBList 13+`, or `13+`). Returns null when no
     * positive advisory age is present.
     */
    fun formatBadge(age: Int?, source: String?): String? {
        if (age == null || age <= 0) return null
        return when (source?.trim()?.lowercase()) {
            "commonsense", "common_sense", "common sense", "common sense media" -> "Common Sense $age+"
            "mdblist" -> "MDBList $age+"
            else -> "$age+"
        }
    }
}
