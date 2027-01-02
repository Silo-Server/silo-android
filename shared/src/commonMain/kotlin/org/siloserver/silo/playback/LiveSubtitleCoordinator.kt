package org.siloserver.silo.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Shows an AI subtitle while the server is still making it.
 *
 * The player pauses when the viewer asks for one, and resumes with the first
 * lines, which the server makes from the playhead on. After
 * [FIRST_CUES_TIMEOUT_MS] without any it resumes and the job goes on in the
 * background. The lines cover the subtitle that was on, which is still the
 * player's choice underneath, so ending them brings it back. They can't cover
 * one that is burned into the picture: then the job runs in the background.
 *
 * Any choice the viewer makes meanwhile wins ([dismiss]): the job goes on, and
 * its subtitle is only listed.
 *
 * The caller polls the job and says how it ended ([finished], [ended]).
 * Realtime events only add lines, so a lost connection costs the preview and
 * never the subtitle.
 *
 * Call it on the scope's thread.
 */
class LiveSubtitleCoordinator(
    private val scope: CoroutineScope,
    private val playback: Playback,
) {
    /** The player this drives. */
    interface Playback {
        /** Whether the viewer or this coordinator has paused it; buffering doesn't count. */
        val isPaused: Boolean

        /** False while others watch along (a Watch Party, a Remote group), whom one viewer's subtitle must not stop. */
        val mayPause: Boolean
        val positionSeconds: Double

        /** Whether the subtitle that is on is part of the picture. */
        val subtitleBurnedIn: StateFlow<Boolean>

        /** Changes with every play and every pause that is asked for, also when it changes nothing. */
        val playIntent: Long
        fun setPaused(paused: Boolean)

        /** Returns once [isPaused] is false or [playIntent] is no longer [intent]. */
        suspend fun awaitPlayIntentAfter(intent: Long)
    }

    enum class Notice {
        /** Playback waits for the first lines. */
        PreparingPaused,

        /** The lines are on their way and playback isn't waiting for them. */
        Preparing,

        /** No lines will show for now. The finished subtitle will still arrive. */
        Background,
    }

    /** What is on screen in place of the player's own subtitle. */
    data class Track(val label: String?, val language: String?, val cues: List<LiveSubtitleCue>)

    data class State(val notice: Notice? = null, val track: Track? = null) {
        /** For the controls and menus, which name the track and must not redraw with every batch of lines. */
        fun withoutCues(): State = if (track == null) this else copy(track = track.copy(cues = emptyList()))
    }

    private class Request(val mediaFileId: Int) {
        var jobId: Long? = null
        var label: String? = null
        var language: String? = null

        /** The [Playback.playIntent] this coordinator paused with, while that pause is its own to end. */
        var pausedWith: Long? = null
        var cues = emptyList<LiveSubtitleCue>()
        /** The viewer chose something else; the finished subtitle is listed but not selected. */
        var dismissed = false
        var finished = false
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var request: Request? = null
    private var waiting: Job? = null
    private var watchingPause: Job? = null
    private var watchingPicture: Job? = null

    /** The last job that ended, whose late events must not start it again. */
    private var endedJobId: Long? = null

    /** The viewer asked for a subtitle of [mediaFileId]. */
    fun begin(mediaFileId: Int) {
        ended()
        val request = Request(mediaFileId).also { this.request = it }
        if (playback.subtitleBurnedIn.value) {
            continueInBackground(request)
        } else {
            val pauses = playback.mayPause && !playback.isPaused
            if (pauses) pause(request)
            _state.value = State(if (pauses) Notice.PreparingPaused else Notice.Preparing)
            waiting = scope.launch {
                delay(FIRST_CUES_TIMEOUT_MS)
                continueInBackground(request)
            }
        }
        watchingPicture = scope.launch { playback.subtitleBurnedIn.collect { showLines(request) } }
    }

    private fun pause(request: Request) {
        playback.setPaused(true)
        val intent = playback.playIntent
        request.pausedWith = intent
        watchingPause = scope.launch {
            playback.awaitPlayIntentAfter(intent)
            // The viewer played, or a sleep timer or a cast paused as well:
            // how playback goes on is theirs to say.
            request.pausedWith = null
            playbackNoLongerWaits()
        }
    }

    /** Headphones were unplugged or another app took the sound. The first lines must not play aloud then. */
    fun soundLost() {
        val request = request ?: return
        watchingPause?.cancel()
        request.pausedWith = null
        playbackNoLongerWaits()
    }

    private fun playbackNoLongerWaits() =
        _state.update { if (it.notice == Notice.PreparingPaused) it.copy(notice = Notice.Preparing) else it }

    /**
     * The server accepted the request as [jobId]. With [live] false it streams
     * no lines to this player, so there is nothing to wait for.
     */
    fun accepted(jobId: Long, live: Boolean) {
        val request = request ?: return
        if (request.jobId != jobId) {
            request.jobId = jobId
            request.cues = emptyList()
            _state.update { it.copy(track = null) }
        }
        if (!live && !request.dismissed && request.cues.isEmpty()) continueInBackground(request)
    }

    fun onEvent(event: PlaybackSubtitleTranslation) {
        val request = request ?: return
        if (event.mediaFileId != request.mediaFileId || event.jobId == endedJobId) return
        // The first events can arrive before the answer that names the job.
        if (event.jobId != (request.jobId ?: event.jobId)) return
        request.jobId = event.jobId
        when (event) {
            is PlaybackSubtitleTranslation.Started -> {
                request.label = event.label
                request.language = event.language
            }
            is PlaybackSubtitleTranslation.Cues -> if (event.cues.isNotEmpty()) addCues(request, event.cues)
        }
    }

    private fun addCues(request: Request, cues: List<LiveSubtitleCue>) {
        request.cues = (request.cues + cues).distinct().sortedBy(LiveSubtitleCue::startSeconds).withinLimit()
        showLines(request)
    }

    /** Puts what has arrived on screen, or takes it down while the picture has a subtitle in it. */
    private fun showLines(request: Request) {
        if (request.dismissed) return
        if (playback.subtitleBurnedIn.value) {
            val state = _state.value
            val waitsForLines = state.notice == Notice.PreparingPaused || state.notice == Notice.Preparing
            when {
                request.finished -> _state.value = State()
                waitsForLines || state.track != null -> continueInBackground(request)
            }
        } else if (request.cues.isNotEmpty()) {
            if (!request.finished) waiting?.cancel()
            _state.value = State(track = Track(request.label, request.language, request.cues))
            resume(request)
        }
    }

    /** Drops the lines longest past first; those near or ahead of the playhead stay. */
    private fun List<LiveSubtitleCue>.withinLimit(): List<LiveSubtitleCue> {
        val excess = size - MAX_CUES
        if (excess <= 0) return this
        val past = playback.positionSeconds - KEEP_BEHIND_SECONDS
        return drop(takeWhile { it.endSeconds < past }.size.coerceAtMost(excess))
    }

    private fun continueInBackground(request: Request) {
        _state.value = State(Notice.Background)
        resume(request)
        val previous = waiting
        waiting = scope.launch {
            delay(BACKGROUND_NOTICE_MS)
            _state.update { if (it.notice == Notice.Background) it.copy(notice = null) else it }
        }
        // Last, because the wait that ran out calls this itself.
        previous?.cancel()
    }

    /** Undoes the pause made here, unless anyone has asked for play or pause since. */
    private fun resume(request: Request) {
        watchingPause?.cancel()
        val pausedWith = request.pausedWith ?: return
        request.pausedWith = null
        if (playback.isPaused && playback.playIntent == pausedWith) playback.setPaused(false)
    }

    /** The viewer picked another subtitle, or Off, before or after the first lines came. */
    fun dismiss() {
        val request = request ?: return
        request.dismissed = true
        if (!request.finished) waiting?.cancel()
        _state.value = State()
        resume(request)
    }

    /**
     * The subtitle is stored. Returns whether to select it: not after the
     * viewer chose something else. The lines stay until [handedOver] so there
     * is no gap, or [HANDOVER_TIMEOUT_MS] when it never comes on.
     */
    fun finished(): Boolean {
        val request = request ?: return true
        if (request.dismissed) {
            ended()
            return false
        }
        request.finished = true
        waiting?.cancel()
        _state.update { it.copy(notice = null) }
        resume(request)
        if (_state.value.track == null) ended() else waiting = scope.launch {
            delay(HANDOVER_TIMEOUT_MS)
            ended()
        }
        return true
    }

    /** A stored subtitle is selected and about to draw. */
    fun handedOver() {
        if (request?.finished != true) return
        waiting?.cancel()
        waiting = scope.launch {
            delay(HANDOVER_GRACE_MS)
            ended()
        }
    }

    /** The job failed or was cancelled, or its lines are no longer needed. */
    fun ended() {
        waiting?.cancel()
        watchingPicture?.cancel()
        val request = request ?: return
        this.request = null
        endedJobId = request.jobId
        _state.value = State()
        resume(request)
    }

    /**
     * The player loads again, or another title. Returns whether the pause in
     * effect was this coordinator's, which the new load must not keep.
     */
    fun reset(): Boolean {
        val request = request
        val ownPause = request?.pausedWith != null && playback.isPaused && playback.playIntent == request.pausedWith
        request?.pausedWith = null
        ended()
        return ownPause
    }

    companion object {
        const val FIRST_CUES_TIMEOUT_MS = 30_000L
        const val BACKGROUND_NOTICE_MS = 5_000L
        const val HANDOVER_GRACE_MS = 1_000L
        const val HANDOVER_TIMEOUT_MS = 10_000L

        /** More lines than a long film has. */
        const val MAX_CUES = 5_000
        const val KEEP_BEHIND_SECONDS = 60.0
    }
}
