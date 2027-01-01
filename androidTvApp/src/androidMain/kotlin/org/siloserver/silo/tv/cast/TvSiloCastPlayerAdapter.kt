package org.siloserver.silo.tv.cast

import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastPlaybackState

/** What is on the TV, as the phones see and control it. Called on the main thread unless it says otherwise. */
interface TvSiloCastPlayer {
    /** False when nothing came of it, so the phone hears that. */
    fun handle(command: SiloCastControlCommand): Boolean

    /** Null once nothing is on any more, though the screen has not let go yet. */
    fun state(): SiloCastPlaybackState?

    /**
     * Non-null when a phone's launch must not replace this player (a Watch
     * Party is playing): the reason, sent back to the phone as an error.
     * Called off the main thread.
     */
    fun refuseLaunch(): String? = null

    /** A phone's launch has no picture here yet. Called off the main thread. */
    val isLaunching: Boolean get() = false

    /** One channel gives way to another in its own player. Anything else ends first. */
    val isChannel: Boolean get() = false

    /** The name of the channel that is on, for a phone that doesn't know channels. */
    val channelName: String? get() = null

    /** A newer launch of a channel is being looked up. What still opens here no longer counts. */
    fun holdLaunch() = Unit

    /** Nothing comes of the newer launch. What was on before both comes [back], unless the viewer chose something here. */
    fun endHeldLaunch(back: Boolean) = Unit

    /** The viewer went back from a launch that opens here. What was on before it is back. */
    fun leaveLaunch() = Unit

    /** What a phone without `live_tv_v1` sees and controls instead. Null is a TV with nothing on. */
    fun withoutChannel(): TvSiloCastPlayer? = this
}

class TvSiloCastPlayerAdapter(
    private val play: () -> Boolean,
    private val pause: () -> Boolean,
    private val playPause: () -> Boolean,
    private val seek: (Double) -> Boolean,
    private val stop: () -> Unit,
    /** False for a track that is not in the menu any more, so the phone hears that nothing changed. */
    private val selectAudio: (Long) -> Boolean,
    private val selectSubtitle: (Long?) -> Boolean,
    private val setPlaybackSpeed: (Double) -> Unit,
    private val setQuality: (String) -> Unit,
    private val setVideoGravity: (String) -> Unit,
    private val setSubtitleSyncMs: (Int) -> Unit,
    private val setSubtitlePosition: (String) -> Unit,
    private val setVolume: (Double) -> Unit,
    private val setMuted: (Boolean) -> Unit,
    private val playNext: () -> Boolean,
    private val invokeAction: (String) -> Boolean = { false },
    private val allowed: (String) -> Boolean = { true },
    private val launchRefusal: () -> String? = { null },
    private val leave: () -> Unit = {},
    private val playing: () -> SiloCastPlaybackState?,
) : TvSiloCastPlayer {
    override fun state() = playing()

    override fun refuseLaunch() = launchRefusal()

    override fun leaveLaunch() = leave()

    override fun handle(command: SiloCastControlCommand): Boolean {
        if (!allowed(command.name)) return false
        // Field mapping follows Apple's SiloControlCommand exactly: seek uses
        // `seconds`, quality/gravity/subtitle-position share `value`, subtitle
        // delay is `milliseconds`, mute rides `enabled`.
        when (command.name) {
            SiloCastControlCommand.ContextAction -> return command.value?.let(invokeAction) == true
            SiloCastControlCommand.Play -> return play()
            SiloCastControlCommand.Pause -> return pause()
            SiloCastControlCommand.PlayPause -> return playPause()
            SiloCastControlCommand.Stop -> stop()
            SiloCastControlCommand.Seek -> return command.seconds?.takeIf { it.isFinite() && it >= 0 }?.let(seek) == true
            SiloCastControlCommand.SelectAudioTrack -> return command.trackId?.let(selectAudio) == true
            SiloCastControlCommand.SelectSubtitleTrack -> return selectSubtitle(command.trackId)
            SiloCastControlCommand.SetQuality -> command.value?.let(setQuality) ?: return false
            SiloCastControlCommand.SetPlaybackSpeed -> command.speed?.let(setPlaybackSpeed) ?: return false
            SiloCastControlCommand.SetVideoGravity -> command.value?.let(setVideoGravity) ?: return false
            SiloCastControlCommand.SetSubtitleSyncMs -> command.milliseconds?.let(setSubtitleSyncMs) ?: return false
            SiloCastControlCommand.SetSubtitlePosition -> command.value?.let(setSubtitlePosition) ?: return false
            SiloCastControlCommand.SetVolume -> command.volume?.let(setVolume) ?: return false
            SiloCastControlCommand.SetMuted -> command.enabled?.let(setMuted) ?: return false
            SiloCastControlCommand.PlayNext -> return playNext()
            else -> return false
        }
        return true
    }
}
