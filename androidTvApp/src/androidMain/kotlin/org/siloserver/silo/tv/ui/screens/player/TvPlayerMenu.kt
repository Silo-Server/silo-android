package org.siloserver.silo.tv.ui.screens.player

/**
 * The player's menus, mirroring tvOS `TVPlayerMenu`. Audio, Subtitles and
 * Playback sit on the transport row and open above the timeline; Info opens
 * at the top of the screen with Down.
 */
internal enum class TvPlayerMenu { Info, Audio, Subtitles, Playback }

/** What the Playback menu opens in its own place. Back returns to the row that opened it. */
internal enum class TvPlaybackDetail { Chapters, Info, Stats }

/**
 * The menu buttons on the transport row, in order. Audio needs something to
 * change: another track, or a delay the output can apply. Subtitles needs a
 * track, or a way to find or make one. Playback is always there.
 */
internal fun tvPlayerMenuControls(
    audioTrackCount: Int,
    audioDelayAvailable: Boolean,
    hasSubtitleTracks: Boolean,
    canFindSubtitles: Boolean,
): List<TvPlayerMenu> = buildList {
    if (audioTrackCount > 1 || audioDelayAvailable) add(TvPlayerMenu.Audio)
    if (hasSubtitleTracks || canFindSubtitles) add(TvPlayerMenu.Subtitles)
    add(TvPlayerMenu.Playback)
}

/** A focusable control on the transport row, so focus can return to it when a menu closes. */
internal sealed interface TvTransportTarget {
    data object SkipBack : TvTransportTarget
    data object PlayPause : TvTransportTarget
    data object SkipForward : TvTransportTarget
    data object UpNext : TvTransportTarget
    data class Menu(val menu: TvPlayerMenu) : TvTransportTarget
    data object Close : TvTransportTarget
}

/**
 * Where focus goes when the HUD closes onto the controls: the closed menu's
 * own button, or (null) the scrubber when it has none (Info, which opens only
 * with the controls hidden) or it left the row meanwhile (tvOS
 * `TVPlayerControls.onChange(of: isHUDPresented)`).
 */
internal fun tvTransportTargetAfterMenu(
    menu: TvPlayerMenu,
    menus: List<TvPlayerMenu>,
): TvTransportTarget? = TvTransportTarget.Menu(menu).takeIf { menu in menus }
