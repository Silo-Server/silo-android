package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import org.siloserver.silo.cast.SiloCastChannelError
import org.siloserver.silo.cast.SiloCastChannelState
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.cast.SiloCastTrack
import org.siloserver.silo.common.i18n.EnglishText
import org.siloserver.silo.common.livetv.ChannelLaunch
import org.siloserver.silo.common.livetv.LiveRooms
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.common.livetv.LiveStreamPlayer
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.common.livetv.isStreamLimit
import org.siloserver.silo.common.livetv.troubleTitle
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.tv.cast.TvSiloCastPlayer
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import org.siloserver.silo.tv.cast.TvSiloCastReceiverPolicy
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

/**
 * The open channel as phones see and control it: one for both kinds of channel, from the moment it opens until
 * the viewer leaves, across its programs, a change to another channel and a start that was refused.
 */
internal class TvChannelRemote(
    private val viewer: LiveViewer,
    private val stream: LiveStreamPlayer,
    private val scheduled: LiveTvChannelViewModel,
    private val picture: TvChannelPicture,
    private val receiver: TvSiloCastReceiver,
    /** Leaves the channel for the guide. */
    private val leave: () -> Unit,
    /** Tries a channel that stopped once more. */
    private val startAgain: () -> Unit,
) : TvSiloCastPlayer {
    /** The library's player of a scheduled channel's program, while one is on. */
    var program: TvSiloCastPlayer? = null

    /** The viewer's other devices. Play and Pause are for all rooms of a channel, which have no rewind. */
    var rooms: LiveRooms? = null

    private val TvChannel.isLive: Boolean get() = mode == "live"

    /** A phone that doesn't know channels controls the program of a scheduled one, and sees an idle TV otherwise. */
    override fun withoutChannel(): TvSiloCastPlayer? = program.takeIf { viewer.channel?.isLive == false }

    override val isChannel get() = true

    override val isLaunching get() = viewer.isLaunching

    override val channelName get() = viewer.channel?.name

    override fun holdLaunch() = viewer.holdLaunch()

    override fun endHeldLaunch(back: Boolean) {
        if (!viewer.endHeldLaunch(back)) close()
    }

    /** Back, while a phone's channel opens. The channel from before is back, or the guide, and the phone stays. */
    fun backFromLaunch(): Boolean {
        if (!receiver.backFromChannelLaunch()) return false
        if (!viewer.leaveLaunch()) close()
        return true
    }

    fun launch(launch: TvSiloCastReceiver.Launch, target: TvSiloCastReceiver.Launch.Target.Channel, open: (ChannelLaunch, again: () -> Unit) -> Unit) = open(
        ChannelLaunch(
            id = launch.id,
            station = target.station,
            requestId = target.request.requestId,
            // A channel that isn't registered yet takes the launch then.
            onOpening = { receiver.confirmLaunch(launch.id).also { if (it) receiver.continueWithLaunch(this, launch.id) } },
            onRefused = { why ->
                if (why.isStreamLimit) {
                    receiver.channelLaunchFailed(launch.id, SiloCastChannelError.StreamLimit, "No stream is free for this channel.")
                } else {
                    receiver.channelLaunchFailed(launch.id, SiloCastChannelError.Unavailable, TvSiloCastReceiverPolicy.CHANNEL_UNAVAILABLE_MESSAGE)
                }
                if (viewer.channel?.id == target.station.id) close()
            },
            onCancelled = { receiver.channelLaunchCancelled(launch.id) },
        ),
    ) {
        // To open a channel is to watch it now, also when it is on already.
        if (status().failed) {
            viewer.scheduledStatus = StreamStatus()
            startAgain()
        } else goLive()
    }

    override fun handle(command: SiloCastControlCommand): Boolean {
        val station = viewer.channel ?: return false
        return when (command.name) {
            SiloCastControlCommand.Stop -> stop(station)
            SiloCastControlCommand.Play -> setPlaying(station, true)
            SiloCastControlCommand.Pause -> setPlaying(station, false)
            SiloCastControlCommand.PlayPause -> setPlaying(station, status().paused)
            SiloCastControlCommand.Seek -> command.seconds?.takeIf { it.isFinite() }?.let { seek(station, it) } == true
            SiloCastControlCommand.GoLive -> goLive()
            SiloCastControlCommand.SelectAudioTrack,
            SiloCastControlCommand.SelectSubtitleTrack,
            SiloCastControlCommand.SetQuality,
            SiloCastControlCommand.SetVolume,
            SiloCastControlCommand.SetMuted,
            -> if (station.isLive) handleLive(command) else program?.handle(command) == true
            else -> false
        }
    }

    /** For the viewer's other devices. */
    fun stop() { viewer.channel?.let(::stop) }

    private fun stop(station: TvChannel): Boolean {
        // The library's player leaves the channel itself, once its session's stop is on the way.
        if (station.isLive || program?.handle(SiloCastControlCommand.stop()) != true) close()
        return true
    }

    private fun close() {
        leave()
        stream.stop()
    }

    private fun setPlaying(station: TvChannel, playing: Boolean): Boolean {
        val status = status()
        if (!canPause(station, status)) return false
        when {
            rooms?.setRooms(playing) == true -> Unit
            station.isLive -> return stream.setPlaying(playing)
            program != null -> return program?.handle(if (playing) SiloCastControlCommand.play() else SiloCastControlCommand.pause()) == true
            status.paused == playing -> viewer.scheduledToggle?.invoke()
        }
        return true
    }

    private fun seek(station: TvChannel, seconds: Double): Boolean {
        val span = span() ?: return false
        val to = span.clamped(seconds)
        if (station.isLive) stream.seekTo(to) else viewer.scheduledSeek?.invoke(to) ?: return false
        return true
    }

    private fun goLive(): Boolean {
        if (status().failed) return false
        val station = viewer.channel ?: return false
        if (station.isLive) return isTuned(station) && stream.goLive()
        viewer.scheduledLive?.invoke() ?: return false
        return true
    }

    private fun handleLive(command: SiloCastControlCommand): Boolean {
        when (command.name) {
            SiloCastControlCommand.SelectAudioTrack -> picture.audio.getOrNull(command.trackId?.toInt() ?: -1)?.select?.invoke() ?: return false
            // Off comes first.
            SiloCastControlCommand.SelectSubtitleTrack -> picture.subtitles.getOrNull(command.trackId?.toInt() ?: 0)?.select?.invoke() ?: return false
            SiloCastControlCommand.SetVolume -> {
                val volume = command.volume?.takeIf { stream.volume != null } ?: return false
                receiver.recordPlayerVolume(volume)
                stream.volume = volume.toFloat()
            }
            SiloCastControlCommand.SetMuted -> {
                val muted = command.enabled ?: return false
                val current = stream.volume ?: return false
                receiver.recordPlayerMuted(muted, current.toDouble())
                stream.volume = if (muted) 0f else receiver.retainedPlayerVolume().toFloat()
            }
            else -> return false
        }
        return true
    }

    private fun status(): StreamStatus {
        val station = viewer.channel ?: return StreamStatus()
        if (!station.isLive) return viewer.scheduledStatus
        return if (isTuned(station)) stream.state.value else StreamStatus()
    }

    /** The live player is at [station]. One just picked is not there yet, and can't be told anything. */
    private fun isTuned(station: TvChannel): Boolean = stream.state.value.live.channelId == station.id

    /** A scheduled channel without a picture that gets one by itself. */
    private fun waits(station: TvChannel, phase: ChannelPhase): Boolean = !station.isLive && viewer.scheduledStop == null &&
        (phase == ChannelPhase.BetweenPrograms || phase == ChannelPhase.Unreachable || (phase as? ChannelPhase.StartFailed)?.retrying == true)

    private fun span(): LiveSpan? {
        if (!status().hasPicture || rooms?.grouped == true) return null
        return if (viewer.channel?.isLive == true) stream.span() else viewer.scheduledSpan?.invoke()
    }

    private fun canPause(station: TvChannel, status: StreamStatus): Boolean =
        !status.failed && if (station.isLive) isTuned(station) else viewer.scheduledToggle != null

    override fun state(): SiloCastPlaybackState? {
        val station = viewer.channel ?: return null
        val status = status()
        val span = span()
        val schedule = scheduled.state.value
        val film = if (station.isLive) null else program?.state()
        val error = viewer.troubleTitle(status, schedule.phase)?.let { EnglishText.string(it) ?: "This channel can't be played." }
        val opens = viewer.isOpening
        val waits = waits(station, schedule.phase)
        val volume = if (station.isLive) receiver.resolvePlayerVolume(stream.volume?.toDouble()) else null
        val name = listOfNotNull(station.number, station.name).joinToString(" ")
        return SiloCastPlaybackState(
            contentId = film?.contentId,
            sessionId = viewer.viewing?.id,
            title = viewer.programTitle(station, schedule, scheduled.serverNow()) ?: film?.title?.takeIf { it.isNotBlank() } ?: station.name,
            subtitle = name,
            isPlaying = status.hasPicture && !status.paused && !opens,
            isLoading = error == null && (opens || (!status.failed && status.tuning)),
            isBuffering = error == null && (waits || (!status.failed && (status.loading || status.recovering))),
            currentTime = span?.position ?: film?.currentTime ?: 0.0,
            duration = if (station.isLive) span?.live ?: 0.0 else film?.duration ?: 0.0,
            audioTracks = film?.audioTracks ?: picture.audio.mapIndexed { index, track -> SiloCastTrack("audio", index.toLong(), track.name) },
            subtitleTracks = film?.subtitleTracks ?: picture.subtitles.drop(1).mapIndexed { index, track ->
                SiloCastTrack("subtitle", index + 1L, track.name)
            },
            selectedAudioTrackId = if (film != null) film.selectedAudioTrackId
                else picture.audio.indexOfFirst { it.selected }.takeIf { it >= 0 }?.toLong(),
            selectedSubtitleTrackId = if (film != null) film.selectedSubtitleTrackId
                else picture.subtitles.indexOfFirst { it.selected }.takeIf { it > 0 }?.toLong(),
            qualityOptions = film?.qualityOptions.orEmpty(),
            activeQualityId = film?.activeQualityId ?: "auto",
            isQualitySwitching = false,
            playbackSpeed = 1.0,
            supportsPlaybackSpeed = false,
            videoGravity = "fit",
            hdrEnabled = false,
            supportsVideoGravity = false,
            supportsHDRToggle = false,
            volume = volume?.volume ?: film?.volume ?: 1.0,
            isMuted = volume?.isMuted ?: film?.isMuted ?: false,
            hasNextEpisode = false,
            error = error,
            channel = SiloCastChannelState(
                id = station.id,
                kind = if (station.isLive) SiloCastChannelState.Live else SiloCastChannelState.Scheduled,
                canPause = canPause(station, status),
                seekStart = span?.earliest,
                livePosition = span?.live,
                requestId = viewer.viewing?.requestId,
            ),
        )
    }
}

/**
 * Hands the phone's login back as soon as Live TV's guide is next, however the phone's launches ended, and returns
 * what the viewer's own picks go through: nothing they pick from the guide plays under that login. [ask] may have a
 * question first. With a phone's channel on, another one plays under the same login.
 */
@Composable
internal fun rememberPicksUnderOwnLogin(
    viewer: LiveViewer,
    receiver: TvSiloCastReceiver,
    ask: (() -> Unit) -> Unit,
): (() -> Unit) -> Unit {
    DisposableEffect(receiver) {
        val registration = receiver.registerGuide()
        onDispose { registration.close() }
    }
    val isLent by receiver.isLent.collectAsState()
    val standby by receiver.standbyState.collectAsState()
    val isNext = isLent && viewer.channel == null && standby == null
    LaunchedEffect(receiver, isNext) { if (isNext) receiver.returnGuideToTv() }
    val question by rememberUpdatedState(ask)
    return remember(viewer, receiver) {
        fun mayPick() = !receiver.isLent.value || viewer.channel != null
        val picks: (() -> Unit) -> Unit = { play -> if (mayPick()) question { if (mayPick()) play() } }
        picks
    }
}

/** Shows phones the channel while one is open, and opens those they ask for. */
@Composable
internal fun BindChannelRemote(
    remote: TvChannelRemote,
    viewer: LiveViewer,
    guide: LiveTvGuideViewModel,
    receiver: TvSiloCastReceiver,
    /** A phone's launch of a channel, until it is taken. */
    channelLaunch: TvSiloCastReceiver.Launch?,
    onChannelLaunchTaken: () -> Unit,
    requestPlay: (() -> Unit) -> Unit,
    /** Asks the server to stop whatever still plays. */
    stopSessions: () -> Unit,
) {
    val isOpen = viewer.channel != null
    val activity = androidx.activity.compose.LocalActivity.current
    DisposableEffect(receiver, remote, isOpen) {
        if (!isOpen) return@DisposableEffect onDispose {}
        val registration = receiver.registerPlayer(remote, launchId = viewer.launchId, onStaleLaunch = { viewer.leave(guide) })
        onDispose {
            // First: with the registration a phone's login can end, and that waits only for stops already asked for.
            if (viewer.channel == null || activity?.isChangingConfigurations != true) stopSessions()
            registration.close()
        }
    }
    DisposableEffect(viewer, receiver) {
        viewer.onPicked = { receiver.cancelChannelOnItsWay() }
        onDispose { viewer.onPicked = null }
    }
    LaunchedEffect(channelLaunch) {
        val target = channelLaunch?.target as? TvSiloCastReceiver.Launch.Target.Channel ?: return@LaunchedEffect
        onChannelLaunchTaken()
        remote.launch(channelLaunch, target) { launch, again -> viewer.launch(launch, guide, requestPlay, again) }
    }
}
