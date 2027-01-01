package org.siloserver.silo.android.cast

import org.siloserver.silo.common.i18n.getStringWithNames
import android.content.res.Resources
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.cast.SiloCastChannelState
import org.siloserver.silo.cast.SiloCastCloseReason
import org.siloserver.silo.cast.SiloCastContextAction
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.playback.combinedSubtitleSelectionIndexes
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastNowPlayingSummary
import org.siloserver.silo.common.cast.SiloCastTarget
import org.siloserver.silo.network.AuthScopeSnapshot
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * A Roku takes `launch` track indexes as the values `/api/v2/playback/start`
 * takes (silo-roku `docs/silocontrol.md` section 7.2): the audio ordinal,
 * which is the detail picker's position already, and the COMBINED subtitle
 * ordinal (externals first), which the picker's catalog position is not.
 * Other TVs keep receiving the catalog position they have always read.
 */
object SiloCastRokuTracks {
    /**
     * [playback] with its subtitle index as the combined ordinal in the
     * launched version, found by `fileId` (or the only version). Off (negative)
     * stays off. A choice that can't be mapped is dropped so the Roku picks by
     * its own rules, rather than showing a different track.
     */
    fun forRoku(playback: SiloCastPlaybackRequest, versions: List<FileVersion>): SiloCastPlaybackRequest {
        val position = playback.subtitleTrackIndex ?: return playback
        if (position < 0) return playback
        val version = versions.firstOrNull { it.fileId == playback.fileId } ?: versions.singleOrNull()
        val combined = version?.subtitleTracks?.let(::combinedSubtitleSelectionIndexes)?.getOrNull(position)
        return playback.copy(subtitleTrackIndex = combined)
    }
}

/** What the phone does when the TV closes its session (silo-apple `SiloControlCloseResponse`). */
sealed interface SiloCastCloseResponse {
    /** Connect again quietly, as after a dropped link. */
    data object Reconnect : SiloCastCloseResponse

    /** End the session. With [forgetTarget], no later foreground probe silently reattaches to that TV. */
    data class LetGo(val forgetTarget: Boolean) : SiloCastCloseResponse
}

object SiloCastClosePolicy {
    /**
     * A TV without `multi_controller` closes only to hand the slot to another
     * phone or because someone pressed Disconnect, so the phone lets go and
     * forgets it, as it always has. A TV that keeps several controllers says
     * why: a deliberate disconnect (or no reason) still forgets the TV, a
     * timeout reconnects, and the rest end the session but let a later
     * foreground find the TV again.
     */
    fun response(reason: String?, tvKeepsOtherControllers: Boolean): SiloCastCloseResponse {
        if (!tvKeepsOtherControllers) return SiloCastCloseResponse.LetGo(forgetTarget = true)
        return when (reason) {
            SiloCastCloseReason.Timeout -> SiloCastCloseResponse.Reconnect
            null, SiloCastCloseReason.TvDisconnected -> SiloCastCloseResponse.LetGo(forgetTarget = true)
            else -> SiloCastCloseResponse.LetGo(forgetTarget = false)
        }
    }
}

/** How far back the channel goes, up to live, or null when it can't be rewound. */
internal val SiloCastChannelState.span: ClosedFloatingPointRange<Double>?
    get() {
        val from = seekStart ?: return null
        val to = livePosition ?: return null
        return (from..to).takeIf { to > from }
    }

/** Who uses this phone, as what it shows of a pick needs to know at once. */
data class SiloCastViewer(val serverId: String, val accountId: String?, val profileId: String?)

val ServerEntry.viewer: SiloCastViewer get() = SiloCastViewer(id, accountId, profileId)

/** What a tap on this phone asks a TV to play. */
sealed interface SiloCastPlay {
    val serverId: String

    data class Title(val request: SiloCastLaunchRequest) : SiloCastPlay {
        override val serverId get() = request.serverId
    }

    /** The TV's state carries [requestId] once it is on the channel. */
    data class Channel(
        val pickedBy: SiloCastViewer,
        val channel: TvChannel,
        /** [pickedBy] to compare with who is there later. Somebody who left and came back is not the same. */
        internal val owner: Deferred<AuthScopeSnapshot?>,
        val requestId: String = UUID.randomUUID().toString(),
    ) : SiloCastPlay {
        override val serverId get() = pickedBy.serverId
        private val ended = CompletableDeferred<SiloCastChannelOutcome>()

        /** What came of this request. It is kept for as long as somebody asks. */
        val outcome: Deferred<SiloCastChannelOutcome> get() = ended

        /** Whoever asked may know that already, a moment before the Remote's state shows it. */
        internal val isOver: Boolean get() = ended.isCompleted

        /** Only the first end counts. */
        internal fun end(outcome: SiloCastChannelOutcome) { ended.complete(outcome) }

        /** The TV had been asked for the channel that this one replaces, and may play that until it is asked for this one. */
        @Volatile
        internal var earlierMayPlay = false

        /** The TV does not open it. */
        internal fun refuse(why: SiloCastText?) =
            end(if (earlierMayPlay) SiloCastChannelOutcome.Lost(why) else SiloCastChannelOutcome.Refused(why))
    }
}

/** What became of a channel picked for the TV. */
sealed interface SiloCastChannelOutcome {
    /** Its picture is on the TV. */
    data object Playing : SiloCastChannelOutcome

    /** The TV does not open it. */
    data class Refused(val why: SiloCastText?) : SiloCastChannelOutcome

    /** The TV was lost after it had been asked. It may be playing the channel, or the one picked before. */
    data class Lost(val why: SiloCastText?) : SiloCastChannelOutcome

    /** The viewer said no, stopped it, let go of the TV or sent it a title. */
    data object Dropped : SiloCastChannelOutcome

    /** The viewer went on to another channel. */
    data class Replaced(val by: SiloCastPlay.Channel) : SiloCastChannelOutcome
}

/**
 * Who pressed a button that leads to a channel, and for which TV. Finding the channel takes a while, and the press
 * is no good any more once the viewer stopped the TV, picked something else or is somebody else.
 */
class SiloCastPress internal constructor(
    internal val tv: String,
    internal val owner: Deferred<AuthScopeSnapshot?>,
    internal val intent: Long,
)

/** "5 News", as the TV names it. */
val TvChannel.numberedName: String get() = listOfNotNull(number, name).joinToString(" ")

/**
 * The user's agreement to replace one particular title on the TV, carried from
 * the prompt to the offer's `replacingContentId`.
 */
data class SiloCastReplaceConsent(
    /** The title the user saw when agreeing; null when the TV didn't say. */
    val contentId: String?,
)

/**
 * A launch waiting for the user to agree to replace what the TV plays. Asked
 * either by the phone before sending a different title to an engaged TV, or by
 * the TV when another profile's title is on screen. The wording is resolved
 * when the prompt is drawn ([message], [confirmLabel]).
 */
data class SiloCastPendingReplace(
    val target: SiloCastTarget,
    val play: SiloCastPlay,
    val prompt: SiloCastReplaceReason,
    /** Consent sent with the launch once the user agrees. */
    val consent: SiloCastReplaceConsent,
    /** Who picked it. Nobody else can agree to it. */
    val owner: Deferred<AuthScopeSnapshot?>? = null,
) {
    fun message(text: SiloCastReplaceText): String = when (prompt) {
        is SiloCastReplaceReason.FromTv ->
            SiloCastReplacePrompt.tvMessage(prompt.nowPlaying, target.name, prompt.fallbackMessage, text)
        is SiloCastReplaceReason.BeforeSending -> text.tvIsPlaying(target.name, prompt.currentTitle)
    }

    fun confirmLabel(text: SiloCastReplaceText): String = when (prompt) {
        is SiloCastReplaceReason.FromTv -> text.replace
        is SiloCastReplaceReason.BeforeSending -> text.playOn(target.name)
    }
}

/** Who asked to confirm the replacement, with what the prompt names. */
sealed interface SiloCastReplaceReason {
    /** The TV refused the handoff; [fallbackMessage] is its own text when it sent no summary. */
    data class FromTv(val nowPlaying: SiloCastNowPlayingSummary?, val fallbackMessage: SiloCastText?) : SiloCastReplaceReason

    /** The phone asks before sending a title over [currentTitle]. */
    data class BeforeSending(val currentTitle: String) : SiloCastReplaceReason
}

/** The replace prompt's wording; the remote supplies the catalog's ([SiloCastResourceReplaceText]). */
interface SiloCastReplaceText {
    val replace: String
    fun resolve(text: SiloCastText): String
    fun playOn(tv: String): String
    fun tvIsPlaying(tv: String, title: String): String
    fun someoneWatchingSomething(tv: String): String
    fun someoneWatching(title: String, tv: String): String
    fun profileWatching(profile: String, title: String, tv: String): String
}

class SiloCastResourceReplaceText(private val resources: Resources) : SiloCastReplaceText {
    override val replace: String get() = resources.getString(CommonR.string.cast_replace_confirm)
    override fun resolve(text: SiloCastText): String = text.resolve(resources)
    override fun playOn(tv: String): String = resources.getStringWithNames(CommonR.string.cast_replace_playOn, tv)
    override fun tvIsPlaying(tv: String, title: String): String =
        resources.getStringWithNames(CommonR.string.cast_replace_tvIsPlaying, tv, title)
    override fun someoneWatchingSomething(tv: String): String =
        resources.getStringWithNames(CommonR.string.cast_replace_someoneWatchingSomething, tv)
    override fun someoneWatching(title: String, tv: String): String =
        resources.getStringWithNames(CommonR.string.cast_replace_someoneWatching, title, tv)
    override fun profileWatching(profile: String, title: String, tv: String): String =
        resources.getStringWithNames(CommonR.string.cast_replace_profileWatching, profile, title, tv)
}

object SiloCastReplacePrompt {
    /** The TV refused the handoff because another profile's title is on screen. */
    fun fromTv(
        target: SiloCastTarget,
        play: SiloCastPlay,
        nowPlaying: SiloCastNowPlayingSummary?,
        fallbackMessage: SiloCastText?,
    ): SiloCastPendingReplace = SiloCastPendingReplace(
        target = target,
        play = play,
        prompt = SiloCastReplaceReason.FromTv(nowPlaying, fallbackMessage),
        consent = SiloCastReplaceConsent(contentId = nowPlaying?.contentId),
    )

    /** The phone is about to send a different title to a TV that is playing one. */
    fun beforeSending(
        target: SiloCastTarget,
        play: SiloCastPlay,
        currentContentId: String,
        currentTitle: String,
    ): SiloCastPendingReplace = SiloCastPendingReplace(
        target = target,
        play = play,
        prompt = SiloCastReplaceReason.BeforeSending(currentTitle),
        consent = SiloCastReplaceConsent(contentId = currentContentId),
    )

    /** Whether sending [contentId] would replace a different title the TV is playing. */
    fun replacesPlayingTitle(playingContentId: String?, contentId: String): Boolean =
        !playingContentId.isNullOrEmpty() && playingContentId != contentId

    /** The same sentence silo-apple builds from the TV's summary. */
    fun tvMessage(
        nowPlaying: SiloCastNowPlayingSummary?,
        tvName: String,
        fallbackMessage: SiloCastText?,
        text: SiloCastReplaceText,
    ): String {
        if (nowPlaying == null) return fallbackMessage?.let(text::resolve) ?: text.someoneWatchingSomething(tvName)
        val what = listOfNotNull(nowPlaying.subtitle, nowPlaying.title)
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
        return nowPlaying.profileName?.let { text.profileWatching(it, what, tvName) }
            ?: text.someoneWatching(what, tvName)
    }
}

/**
 * Resume tokens the TVs issued this phone, held in memory only. A token lets a
 * later connection to the same TV reuse the profile it already holds for this
 * phone without a new approval, as after a Wi-Fi change.
 */
class SiloCastResumeTokens(
    private val serverIdsMatch: (String?, String?) -> Boolean,
) {
    private data class Entry(val serverId: String, val accountId: String?, val profileId: String, val token: String)

    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun token(tvId: String, serverId: String, accountId: String?, profileId: String): String? {
        val entry = entries[tvId] ?: return null
        if (!serverIdsMatch(entry.serverId, serverId) || entry.accountId != accountId || entry.profileId != profileId) return null
        return entry.token
    }

    @Synchronized
    fun store(token: String?, tvId: String, serverId: String, accountId: String?, profileId: String) {
        if (token.isNullOrEmpty()) return
        entries[tvId] = Entry(serverId, accountId, profileId, token)
    }
}

/** One of each action this phone knows. The remote draws a button for each. */
internal fun List<SiloCastContextAction>.offered(): List<SiloCastContextAction> =
    filter { it.name in SiloCastContextAction.knownNames }.distinctBy { it.id }.distinctBy { it.name }
