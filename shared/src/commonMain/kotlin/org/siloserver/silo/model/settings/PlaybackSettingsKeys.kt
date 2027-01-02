package org.siloserver.silo.model.settings

object PlaybackSettingsKeys {
    const val PreferredQuality = "playback.preferred_quality"

    /**
     * The bandwidth half of the quality choice, orthogonal to
     * [PreferredQuality]. Nullable on the wire — uncapped is the *absence* of
     * a value, not a large number — which the local store spells as 0, the one
     * value the contract's 100..200000 range cannot hold.
     */
    const val MaxBitrateKbps = "playback.max_bitrate_kbps"

    /**
     * The pair the phone sends instead of [PreferredQuality] and
     * [MaxBitrateKbps] on mobile data or a metered network, shown as one
     * preset picker. Contract revision 20; see
     * [CellularQuality][org.siloserver.silo.model.settings.CellularQuality].
     */
    const val CellularPreferredQuality = "playback.cellular_preferred_quality"
    const val CellularMaxBitrateKbps = "playback.cellular_max_bitrate_kbps"
    const val AudioLanguage = "playback.audio_language"
    /**
     * Deprecated in contract revision 7 by [IntroSkipMode], which says what a
     * boolean could not: `never` (no prompt at all). Kept because the profile
     * DTO carries it as a NOT NULL column and older clients still read it; the
     * server mirrors the two keys at write time for one release. Nothing in
     * this app should read it except as the pre-revision-7 fallback.
     */
    const val AutoSkipIntro = "playback.auto_skip_intro"

    /**
     * `never` | `ask` | `always` — see
     * [org.siloserver.silo.domain.player.IntroSkipMode] and the server's
     * `docs/design/2026-08-16-intro-skip-mode.md`. Same scopes and resolution
     * order as [AutoSkipIntro], which it supersedes.
     */
    const val IntroSkipMode = "playback.intro_skip_mode"

    /**
     * `never` | `ask` | `always` — see
     * [org.siloserver.silo.domain.player.BufferingQualityMode] and the server's
     * `docs/design/2026-10-17-buffering-quality.md`. Same scopes as
     * [IntroSkipMode]. An older server neither stores nor answers it; a
     * client tells by the key's presence in the server's manifest
     * ([ManifestDetectedKeys]), never by its revision.
     */
    const val BufferingQualityMode = "playback.buffering_quality_mode"

    /**
     * Keys some supported servers lack, detected by their presence in the
     * server's settings manifest rather than by its revision number.
     */
    val ManifestDetectedKeys: Set<String> = setOf(BufferingQualityMode)
    const val AutoSkipRecap = SettingKeys.PLAYBACK_AUTO_SKIP_RECAP
    const val AutoSkipCredits = "playback.auto_skip_credits"
    const val AutoPlayNext = "playback.auto_play_next"
    const val NextUpEnabled = SettingKeys.PLAYBACK_NEXT_UP_ENABLED

    /** Extra seconds the server puts between a live channel and its viewer, from the next start on. */
    const val LiveBufferSeconds = SettingKeys.TV_LIVE_BUFFER_SECONDS

    /** Enums of whole numbers. The generated [SettingKeys.INT_KEYS] leaves them out, but they are JSON numbers too. */
    val NumberChoiceKeys: Set<String> = setOf(LiveBufferSeconds)
    // Renamed at the settings cutover: every other key carries a domain prefix
    // and this one did not, so the contract registers it as
    // playback.subtitle_appearance. Old servers are gone by the time this
    // ships, so there is no dual-write to the server — but the local slot an
    // installed build already wrote is still on disk under the old spelling,
    // so [RenamedLocalKeys] copies it forward once.
    const val SubtitleAppearance = "playback.subtitle_appearance"

    /**
     * Per-dynamic-range subtitle brightness, contract revision 32 — see
     * [org.siloserver.silo.model.settings.SubtitleBrightness]. Its own key so
     * a device can override it without also pinning the subtitle appearance,
     * and the reverse; [DeviceSettingRevisions] keeps it away from older
     * servers.
     */
    const val SubtitleBrightness = "playback.subtitle_brightness"
    const val HdrEnabled = "player.hdr_enabled"
    const val PlaybackSpeed = "player.playback_speed"
    const val AudioSyncMs = "player.audio_sync_ms"
    const val SubtitleSyncMs = "player.subtitle_sync_ms"

    /**
     * The settings manifest revision from which [SubtitleSyncMs] is accepted
     * at profile scope. Older servers store it per device only and refuse
     * `scope=profile` with a 422.
     */
    const val SubtitleSyncProfileMinRevision = 19
    const val VideoGravity = "player.video_gravity"
    const val OrientationMode = "player.orientation_mode"
    // Android shipped this under player.* while Apple and the server used
    // playback.*, so the same preference was two settings and neither client
    // could read the other's. The contract settles on playback.*, and
    // [RenamedLocalKeys] carries the already-written local value across.
    const val NextUpPromptSeconds = "playback.next_up_prompt_seconds"
    const val DvProfile7HDR10Fallback = "player.dv_profile7_hdr10_fallback"
    const val DolbyVisionEnabled = "player.dolby_vision_enabled"
    const val MatchContentFrameRate = "player.match_frame_rate"
    const val SleepTimerDefaultMinutes = "player.sleep_timer_default_minutes"
    const val SubtitleFontSize = "subtitle.font_size"
    const val SubtitleFontFamily = "subtitle.font_family"
    const val SubtitleTextColor = "subtitle.text_color"
    const val SubtitleTextOpacity = "subtitle.text_opacity"
    const val SubtitleBackgroundColor = "subtitle.background_color"
    const val SubtitleBackgroundStyle = "subtitle.background_style"
    const val SubtitleBackgroundOpacity = "subtitle.background_opacity"
    const val SubtitleTextOutline = "subtitle.text_outline"
    const val SubtitleTextOutlineColor = "subtitle.text_outline_color"
    const val SubtitlePosition = "subtitle.position"

    /**
     * Play local theme music on movie and show detail pages, and repeat it
     * while the page stays open. Both default off and need contract revision
     * 11 ([DeviceSettingRevisions]).
     */
    const val ThemeMusicEnabled = SettingKeys.UI_THEME_MUSIC_ENABLED
    const val ThemeMusicLoop = SettingKeys.UI_THEME_MUSIC_LOOP

    /**
     * Local-only flag tracking whether the user has enabled a per-device
     * subtitle appearance override. Mirrors iOS
     * `Keys.subtitleUsesDeviceAppearanceOverride` — never written to the
     * server; the server learns the same fact from the presence of a
     * `subtitle_appearance` device-scoped setting.
     */
    const val SubtitleUsesDeviceOverride = "subtitle.uses_device_override"

    /** Local-only: subtitle appearance follows the OS captioning settings
     *  (tvOS "Match Device Settings" parity). Never server-synced. */
    const val SubtitleMatchesDevice = "subtitle.matches_device.local"

    /** Local-only: opt-in Audiobooks surfaces in navigation (iOS
     *  AppNavPreferences.showAudiobooks parity; hidden by default). */
    const val NavShowAudiobooks = "nav.show_audiobooks.local"

    /**
     * Local-only per-profile flag — when true (default), DownloadWorker is
     * constrained to NetworkType.UNMETERED. Never synced to the server.
     */
    const val DownloadsWifiOnly = "downloads.wifi_only"

    /**
     * Local-only per-profile cleanup preference. When true, the client does not
     * suggest reclaiming watched downloads. Mirrors Apple
     * `downloads.keepWatchedDownloads`.
     */
    const val KeepWatchedDownloads = "downloads.keep_watched"

    /** Whether a new series monitor starts with Delete after watching on. Device-local, like the Apple apps. */
    const val DeleteWatchedForNewMonitors = "downloads.default_delete_watched"

    /**
     * Local-only per-profile default for queued downloads. Values are
     * [org.siloserver.silo.model.download.DownloadQuality.wire] presets.
     * This stays local until the server exposes a synced setting; the selected
     * value is still sent on each download create request.
     */
    const val DefaultDownloadQuality = "downloads.default_quality"

    /**
     * Local-only per-profile setting: seconds to skip back when RESUMING a
     * partially-watched item, so context is re-established. Default 7; 0 = off.
     * Not server-registered, so it stays out of [DeviceSettings] (never pulled
     * from / overwritten by the server cascade).
     */
    const val ResumeRewindSeconds = "player.resume_rewind_seconds"

    /**
     * Local-only per-profile setting: number of consecutive auto-advanced
     * episodes allowed before the "Still watching?" prompt gates the next one
     * (pass-out protection). Default 3; 0 = off (never prompt). Not
     * server-registered → excluded from [DeviceSettings].
     */
    const val PassOutThreshold = "player.passout_threshold"

    /**
     * Local-only per-profile setting. Platform PiP is device/OS-specific and
     * not a server playback preference, so this never enters [DeviceSettings].
     */
    const val PictureInPictureEnabled = "player.picture_in_picture_enabled"

    /**
     * Local-only per-profile setting: how far to expand video whose black bars
     * are encoded into the picture. It depends on reading back decoded frames
     * and on this display's cutout geometry — both device capabilities rather
     * than server playback preferences — so this never enters [DeviceSettings].
     */
    const val LetterboxExpansion = "player.letterbox_expansion"

    /**
     * Local-only per-profile setting, off by default. Skips
     * [org.siloserver.silo.common.player.DisplayHdrProbe]'s panel probe and
     * reports every HDR type (HDR10, HDR10+, HLG, Dolby Vision) as supported,
     * so eligibility is decided by the codec probe alone.
     *
     * Some TVs/AVRs render a dynamic-range type correctly without declaring
     * it in `Display.HdrCapabilities` — HLG in particular carries no static
     * metadata block, unlike HDR10, so a panel can support it while Android's
     * EDID-derived capability query omits it. That under-report makes the
     * server plan an unnecessary tone-mapped transcode for a file the device
     * could have played natively. There is no general fix on the Android
     * side, so this is an explicit, user-acknowledged override rather than a
     * change to the default (fail-closed) probe behavior — the UI pairs it
     * with a warning that an unsupported type can render as a black or
     * incorrectly-colored picture. What the panel truly can decode is a
     * device fact, not a server playback preference, so this never enters
     * [DeviceSettings].
     */
    const val ForceHdrPassthrough = "player.force_hdr_passthrough"

    /**
     * Local-only per-profile TV setting, off by default. Clears the bars
     * around a picture that doesn't fill the screen to transparent instead of
     * painting them opaque black.
     *
     * Some devices composite the app window's SDR black above reference black
     * while HDR or Dolby Vision is on, so painted bars glow grey (Onn 4K Pro,
     * Sony TVs). Others do the reverse and lift the transparent area (Fire TV,
     * Google TV Streamer). Neither the chip vendor nor any platform signal
     * tells them apart (silo-android#475), so the user picks what looks right
     * on their device. It describes this device's compositor, not a playback
     * preference, so this never enters [DeviceSettings].
     */
    const val TrueBlackBars = "player.true_black_bars"

    /**
     * Local-only per-profile TV setting, off by default ("Direct HD Audio
     * Passthrough"). Silo packs Dolby TrueHD, DTS and DTS-HD into IEC 61937
     * itself and writes the bursts to an `ENCODING_IEC61937` AudioTrack, and
     * advertises passthrough for those codecs on an HDMI route
     * (silo-android#823).
     *
     * Some platforms convert those formats in the audio HAL whatever the app
     * asks: Fire OS 7 with Surround Sound set to Dolby Digital Plus turns
     * TrueHD into DD+ and DTS-HD into its DTS core, and its forced surround
     * policy hides what the receiver decodes. No platform signal says the
     * receiver decodes TrueHD or DTS-HD there, so the user vouches for it.
     * Each profile opts in separately on this TV. The choice depends on the
     * attached receiver, so it never syncs through [DeviceSettings].
     */
    const val AppPackedAudioPassthrough = "player.app_packed_audio_passthrough"

    /**
     * Local-only per-profile TV setting ("Surround Passthrough"), a
     * [SurroundPassthroughMode] value. For a sound system that claims a format
     * it can't play: DTS-HD through a TV with plain HDMI ARC is reported as
     * supported and comes out silent (silo-android#1185), and nothing the app
     * can query shows the ARC hop. Like [AppPackedAudioPassthrough] it
     * describes the attached equipment, so it never syncs through
     * [DeviceSettings].
     */
    const val SurroundPassthrough = "player.surround_passthrough"

    val DeviceSettings = listOf(
        PreferredQuality,
        MaxBitrateKbps,
        CellularPreferredQuality,
        CellularMaxBitrateKbps,
        AudioLanguage,
        AutoSkipIntro,
        IntroSkipMode,
        BufferingQualityMode,
        AutoSkipRecap,
        AutoSkipCredits,
        AutoPlayNext,
        NextUpEnabled,
        SubtitleAppearance,
        SubtitleBrightness,
        HdrEnabled,
        PlaybackSpeed,
        AudioSyncMs,
        SubtitleSyncMs,
        VideoGravity,
        OrientationMode,
        NextUpPromptSeconds,
        DvProfile7HDR10Fallback,
        DolbyVisionEnabled,
        MatchContentFrameRate,
        SleepTimerDefaultMinutes,
        SubtitleFontSize,
        SubtitleFontFamily,
        SubtitleTextColor,
        SubtitleTextOpacity,
        SubtitleBackgroundColor,
        SubtitleBackgroundStyle,
        SubtitleBackgroundOpacity,
        SubtitleTextOutline,
        SubtitleTextOutlineColor,
        SubtitlePosition,
        ThemeMusicEnabled,
        ThemeMusicLoop,
        LiveBufferSeconds,
    )

    /**
     * The device settings that also have a profile layer (`profile` is among
     * their allowed scopes), so clearing this device's value falls back to the
     * profile's rather than straight to the contract default. These are the
     * ones that offer "Use profile setting". Keep in step with the settings
     * manifest.
     */
    val ProfileLayeredDeviceSettings: Set<String> = setOf(
        PreferredQuality,
        MaxBitrateKbps,
        CellularPreferredQuality,
        CellularMaxBitrateKbps,
        AudioLanguage,
        AutoSkipIntro,
        IntroSkipMode,
        BufferingQualityMode,
        AutoSkipRecap,
        AutoSkipCredits,
        AutoPlayNext,
        NextUpEnabled,
        NextUpPromptSeconds,
        SubtitleAppearance,
        SubtitleBrightness,
        ThemeMusicEnabled,
        ThemeMusicLoop,
        LiveBufferSeconds,
        // Profile scope from manifest revision 19.
        SubtitleSyncMs,
    )

    /**
     * Strictly the remote Playback keys cleared by "Reset playback for this
     * device". Excludes subtitle appearance/brightness/timing, theme music,
     * and hardware display calibration (HDR, Dolby Vision, Profile 7 fallback,
     * Match frame rate) so resetting playback overrides never wipes subtitles
     * or hardware calibration.
     */
    val PlaybackResetDeviceSettings: Set<String> = setOf(
        PreferredQuality,
        MaxBitrateKbps,
        CellularPreferredQuality,
        CellularMaxBitrateKbps,
        AudioLanguage,
        AutoSkipIntro,
        IntroSkipMode,
        BufferingQualityMode,
        AutoSkipRecap,
        AutoSkipCredits,
        AutoPlayNext,
        NextUpEnabled,
        NextUpPromptSeconds,
        PlaybackSpeed,
        AudioSyncMs,
        VideoGravity,
        OrientationMode,
        SleepTimerDefaultMinutes,
        LiveBufferSeconds,
    )

    /**
     * The keys one control writes together, so going back to the profile's
     * value has to clear them together. Cellular quality is one preset picker
     * over two axes, the intro-skip enum has the deprecated boolean the server
     * mirrors beside it, Next episode combines NextUpEnabled and AutoPlayNext,
     * and Theme music combines ThemeMusicEnabled and ThemeMusicLoop.
     */
    fun deviceOverrideGroup(key: String): List<String> = when (key) {
        CellularPreferredQuality, CellularMaxBitrateKbps -> listOf(CellularPreferredQuality, CellularMaxBitrateKbps)
        IntroSkipMode, AutoSkipIntro -> listOf(IntroSkipMode, AutoSkipIntro)
        NextUpEnabled, AutoPlayNext -> listOf(NextUpEnabled, AutoPlayNext)
        ThemeMusicEnabled, ThemeMusicLoop -> listOf(ThemeMusicEnabled, ThemeMusicLoop)
        else -> listOf(key)
    }

    /**
     * The manifest revision from which the server accepts [key] at profile
     * scope, or null for a key whose profile scope arrived with the key.
     * Read through `SettingsContractRevision.storesPerProfile`.
     */
    fun profileScopeMinimumRevision(key: String): Int? =
        SubtitleSyncProfileMinRevision.takeIf { key == SubtitleSyncMs }

    /** Whether this device holds its own value for [key]'s control. */
    fun hasDeviceOverride(overrides: Set<String>, key: String): Boolean =
        deviceOverrideGroup(key).any { it in overrides }

    /**
     * `old local slot -> current key`, for the two keys the settings cutover
     * renamed.
     *
     * The rename is only a contract question for the *server*; on disk it
     * orphans a value the user already set. Both keys read local-first —
     * subtitle appearance drives downloaded playback with no server in the
     * loop at all, and next-up prompt seconds falls back to its 30s default —
     * so without this copy an upgrade silently reverts both until (and unless)
     * a canonical refresh succeeds. The copy runs once, inside the same
     * sentinel-gated migration that imports the legacy cache, and never
     * overwrites a value already present under the new name.
     */
    val RenamedLocalKeys: Map<String, String> = mapOf(
        "subtitle_appearance" to SubtitleAppearance,
        "player.next_up_prompt_seconds" to NextUpPromptSeconds,
    )
}
