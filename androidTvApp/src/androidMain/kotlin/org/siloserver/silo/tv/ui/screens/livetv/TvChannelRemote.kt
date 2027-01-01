package org.siloserver.silo.tv.ui.screens.livetv

import org.siloserver.silo.cast.SiloCastChannelError
import org.siloserver.silo.cast.SiloCastChannelState
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.cast.SiloCastTrack
import org.siloserver.silo.common.i18n.EnglishText
import org.siloserver.silo.common.livetv.ChannelLaunch
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.common.livetv.LiveStop
import org.siloserver.silo.common.livetv.LiveStreamPlayer
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.common.livetv.troubleTitle
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.tv.cast.TvSiloCastPlayer
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import org.siloserver.silo.tv.cast.TvSiloCastReceiverPolicy
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel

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

    /** The launch the channel on its way to the screen was opened for, until it registers. */
    private var launchId: String? = null

    fun takeLaunch(): String? = launchId.also { launchId = null }

    private val TvChannel.isLive: Boolean get() = mode == "live"

    /** A phone that doesn't know channels controls the program of a scheduled one, and sees an idle TV otherwise. */
    override fun withoutChannel(): TvSiloCastPlayer? = program.takeIf { viewer.channel?.isLive == false }

    override val isChannel get() = true

    override val isLaunching get() = viewer.isLaunching

    fun launch(launch: TvSiloCastReceiver.Launch, target: TvSiloCastReceiver.Launch.Target.Channel, open: (ChannelLaunch, again: () -> Unit) -> Unit) = open(
        ChannelLaunch(
            station = target.station,
            requestId = target.request.requestId,
            onOpening = {
                receiver.confirmLaunch(launch.id).also { if (it && !receiver.continueWithLaunch(this, launch.id)) launchId = launch.id }
            },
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
            station.isLive -> stream.setPlaying(playing)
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
        if (viewer.channel?.isLive == true) stream.goLive() else viewer.scheduledLive?.invoke() ?: return false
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
        // Picked, and not tuned yet.
        return stream.state.value.takeIf { it.live.channelId == station.id } ?: StreamStatus()
    }

    private fun span(): LiveSpan? {
        if (!status().hasPicture) return null
        return if (viewer.channel?.isLive == true) stream.span() else viewer.scheduledSpan?.invoke()
    }

    private fun canPause(station: TvChannel, status: StreamStatus): Boolean =
        !status.failed && (station.isLive || viewer.scheduledToggle != null)

    override fun state(): SiloCastPlaybackState? {
        val station = viewer.channel ?: return null
        val status = status()
        val span = span()
        val schedule = scheduled.state.value
        val film = if (station.isLive) null else program?.state()
        val error = viewer.troubleTitle(status, schedule.phase)?.let { EnglishText.string(it) ?: "This channel can't be played." }
        val volume = if (station.isLive) receiver.resolvePlayerVolume(stream.volume?.toDouble()) else null
        val name = listOfNotNull(station.number, station.name).joinToString(" ")
        return SiloCastPlaybackState(
            contentId = film?.contentId,
            sessionId = viewer.viewing?.id,
            title = viewer.programTitle(station, schedule, scheduled.serverNow()) ?: film?.title?.takeIf { it.isNotBlank() } ?: station.name,
            subtitle = name,
            isPlaying = status.hasPicture && !status.paused,
            isLoading = error == null && !status.failed && (status.tuning || viewer.isOpening),
            isBuffering = error == null && !status.failed && (status.loading || status.recovering),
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

private val LiveStop.isStreamLimit: Boolean
    get() = this in setOf(
        LiveStop.NoStreamSource, LiveStop.NoStreamServer, LiveStop.NoStreamAccount, LiveStop.NoStream, LiveStop.ConversionLimit,
    )
