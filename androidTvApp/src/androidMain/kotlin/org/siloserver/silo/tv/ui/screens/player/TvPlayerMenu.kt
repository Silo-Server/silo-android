package org.siloserver.silo.tv.ui.screens.player

/**
 * The player's menus, mirroring tvOS `TVPlayerMenu`. Audio, Subtitles and
 * Playback open above their buttons; Info opens from its row.
 */
internal enum class TvPlayerMenu { Info, Audio, Subtitles, Playback }

/** What the Playback menu opens in its own place. Back returns to the row that opened it. */
internal enum class TvPlaybackDetail { Stats }

/**
 * The menu buttons on the button row, in order. Subtitles needs a track, or a
 * way to find or make one. Audio needs something to change: another track, or
 * a delay the output can apply. Playback is always there.
 */
internal fun tvPlayerMenuControls(
    audioTrackCount: Int,
    audioDelayAvailable: Boolean,
    hasSubtitleTracks: Boolean,
    canFindSubtitles: Boolean,
): List<TvPlayerMenu> = buildList {
    if (hasSubtitleTracks || canFindSubtitles) add(TvPlayerMenu.Subtitles)
    if (audioTrackCount > 1 || audioDelayAvailable) add(TvPlayerMenu.Audio)
    add(TvPlayerMenu.Playback)
}

/** A focusable control on the button row, so focus can return to it when a menu closes. */
internal sealed interface TvTransportTarget {
    data object PlayPause : TvTransportTarget
    /** Back to the title played before, while it is offered. */
    data object ReturnToTitle : TvTransportTarget
    /** The channel list, on channels. */
    data object Channels : TvTransportTarget
    data class Menu(val menu: TvPlayerMenu) : TvTransportTarget
    data object NextEpisode : TvTransportTarget
    /** Return to, or Go to live on a channel, at the end of the row while it is offered. */
    data object Corner : TvTransportTarget
}

/**
 * Where focus goes when the HUD closes onto the controls: the closed menu's
 * own button, or (null) when it has none: Info opens from its row, and a
 * button can leave the row meanwhile (tvOS
 * `TVPlayerControls.onChange(of: isHUDPresented)`).
 */
internal fun tvTransportTargetAfterMenu(
    menu: TvPlayerMenu,
    menus: List<TvPlayerMenu>,
): TvTransportTarget? = TvTransportTarget.Menu(menu).takeIf { menu in menus }
