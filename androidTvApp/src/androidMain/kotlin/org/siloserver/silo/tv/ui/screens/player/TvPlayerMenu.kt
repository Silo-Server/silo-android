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
 * way to find or make one. Audio needs another track. Playback is always there,
 * with the audio delay of a title that has only one.
 */
internal fun tvPlayerMenuControls(
    audioTrackCount: Int,
    hasSubtitleTracks: Boolean,
    canFindSubtitles: Boolean,
): List<TvPlayerMenu> = buildList {
    if (hasSubtitleTracks || canFindSubtitles) add(TvPlayerMenu.Subtitles)
    if (audioTrackCount > 1) add(TvPlayerMenu.Audio)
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
 * The buttons of the row from left to right, as `TvPlayerTransportCluster`
 * draws them. The corner button stands at the other end of the screen, which
 * in a right-to-left language is the left one.
 */
internal fun tvTransportButtons(
    menus: List<TvPlayerMenu>,
    returnsToTitle: Boolean,
    hasNext: Boolean,
    hasCorner: Boolean,
    rtl: Boolean = false,
): List<TvTransportTarget> = buildList {
    if (hasCorner && rtl) add(TvTransportTarget.Corner)
    add(TvTransportTarget.PlayPause)
    if (returnsToTitle) add(TvTransportTarget.ReturnToTitle)
    menus.forEach { add(TvTransportTarget.Menu(it)) }
    if (hasNext) add(TvTransportTarget.NextEpisode)
    if (hasCorner && !rtl) add(TvTransportTarget.Corner)
}

/** The button [by] places from [from]. A button that has left meanwhile counts as Pause. */
internal fun tvTransportNeighbour(buttons: List<TvTransportTarget>, from: TvTransportTarget, by: Int): TvTransportTarget =
    buttons[(buttons.indexOf(from).coerceAtLeast(0) + by).coerceIn(buttons.indices)]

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
