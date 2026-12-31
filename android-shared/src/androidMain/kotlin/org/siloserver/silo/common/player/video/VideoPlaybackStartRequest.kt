package org.siloserver.silo.common.player.video

import org.siloserver.silo.common.player.PickedQuality
import org.siloserver.silo.common.player.StartParams
import org.siloserver.silo.watchtogether.WatchPartyPlaybackContext

data class VideoPlaybackStartRequest(
    val contentId: String,
    val preferredFileId: Int?,
    val roomId: String?,
    val resumePositionOverride: Double?,
    val audioTrackIndex: Int? = null,
    val subtitleTrackIndex: Int? = null,
    /** Selects the preferred source file version and supplies the default output-quality ceiling. */
    val preferredQualityOverride: String? = null,
    /**
     * Explicit delivery-quality intent from the in-player quality control.
     * Null falls back to [preferredQualityOverride] or the saved profile/device
     * setting. A fixed rung authorizes video transcoding only when the selected
     * source exceeds that rung; it never requests an upscale.
     */
    val playbackQualityIntent: String? = null,
    /**
     * The rung the viewer picked in the player's Quality menu. A start of the
     * same file at that rung sends its cap in place of the saved one, which
     * would hold the rung below its listed rate.
     */
    val pickedQuality: PickedQuality? = null,
    /**
     * Suppresses skip-back-on-resume for starts that are NOT a resume — Start
     * Over, retry, or any commanded position that should land exactly. (Watch
     * Together is detected separately via [roomId].) Default false = a normal
     * resume, which gets the rewind.
     */
    val suppressResumeRewind: Boolean = false,
    /**
     * "Try Anyway" escape hatch: bypass the pre-play server-reachability gate and
     * attempt the normal server path even while the monitor reports the origin
     * unreachable (issue #33). Default false = the gate applies.
     */
    val force: Boolean = false,
    /**
     * Session-only intent captured from the preceding episode. TV resolves it
     * against this request's target catalog only after loading its watch detail.
     */
    val episodeSelectionHandoff: EpisodeSelectionHandoff? = null,
    /**
     * What a server session that vanished was started with, for its renewal.
     * The device's capabilities are detected again, as for a failure replan: a
     * conversion that has failed here since must not be offered once more.
     */
    val recoveryStartParams: StartParams? = null,
    val libraryId: Int? = null,
    /**
     * Watch Party playback: the exact room file, position, and paused state.
     * Room starts never use a downloaded copy, personal resume, or another
     * version, and pin the file through every replan.
     */
    val room: WatchPartyPlaybackContext? = null,
    /**
     * The viewer chose [preferredFileId] (a version picker or the player's
     * version switch), so no replan may swap it for another version.
     */
    val versionChosen: Boolean = false,
    /** The server binds a transfer to one v3 attempt. Never carry it to retries or the next episode. */
    val remoteAttempt: String? = null,
    /** Another screen sent this title here: [subtitleTrackIndex] is the server's number, not a position on the title page. */
    val namesServerSubtitle: Boolean = false,
    /**
     * Audio and subtitle the viewer picked earlier in this player session,
     * laid over the target's effective tracks when it is the same series.
     */
    val carriedTrackChoices: org.siloserver.silo.model.playback.CarriedSeriesTrackChoices? = null,
    /**
     * Live TV channel playback: the tuned file and the channel's position.
     * Channel starts never use a downloaded copy or personal resume, and
     * write no progress.
     */
    val channel: ChannelPlaybackContext? = null,
    /**
     * The viewer's Play or Resume, or an autoplay of the next item. A retry, a
     * renewal, a version switch or another restart in place leaves it false.
     */
    val playIntent: Boolean = false,
) {
    /** Whether this start tells Silo Direct a play was committed: a [playIntent] outside a Watch Party. */
    fun sendsPlayIntent(): Boolean = playIntent && room == null && roomId == null

    /**
     * `allow_alternate_versions` for this start. False pins the file: a Watch
     * Party room, or a version the viewer chose. A renewal keeps what its
     * original start sent. Null leaves a default play free to move to another
     * version, as Auto does under a bandwidth budget.
     */
    fun allowAlternateVersions(): Boolean? =
        if (room != null || versionChosen) false else recoveryStartParams?.allowAlternateVersions

    /**
     * Where a channel start begins: the channel's position now, or the
     * position a renewal carries when that is behind it. Null for library
     * playback. Read when the start request is built, so the time spent
     * preparing does not put the viewer behind the channel. [resumeOnSchedule]
     * is [channelResume] from before the version was chosen.
     */
    fun channelStartPosition(resumeOnSchedule: Double? = channelResume()): Double? = channel?.let { context ->
        val live = context.livePositionSeconds().takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
        resumeOnSchedule?.let { context.offSchedule(it).coerceIn(0.0, live) } ?: live
    }

    /** The position a channel's renewal carries, on the schedule: this start may play another version than the last. */
    fun channelResume(): Double? =
        channel?.let { context -> resumePositionOverride?.takeIf { it.isFinite() && it >= 0.0 }?.let(context::onSchedule) }

    /** This start again on the scheduled file, after [ChannelPlaybackContext.fallBackToSchedule]. */
    fun onScheduledFile(resumeOnSchedule: Double?): VideoPlaybackStartRequest =
        copy(resumePositionOverride = resumeOnSchedule?.coerceAtLeast(0.0))
}
