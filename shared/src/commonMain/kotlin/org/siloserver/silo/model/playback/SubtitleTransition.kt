package org.siloserver.silo.model.playback

sealed interface SubtitleIdentity {
    data object Off : SubtitleIdentity

    data class ServerSidecar(
        val serverIndex: Int,
        val media: SubtitleMediaIdentity? = null,
    ) : SubtitleIdentity

    data class ServerBurnIn(
        val serverIndex: Int,
        val media: SubtitleMediaIdentity? = null,
    ) : SubtitleIdentity

    data class Embedded(
        val serverIndex: Int,
        val media: SubtitleMediaIdentity,
        /** Exact server-probed container identity; never permit metadata fallback. */
        val containerTrackId: String? = null,
        /**
         * The HLS `SUBTITLES` rendition a transcode plan carries this track in.
         * Like [containerTrackId] it is an exact server decision the player
         * selects from its own media, never from a sidecar.
         */
        val hlsRendition: SubtitleHlsRendition? = null,
    ) : SubtitleIdentity {
        /** The server chose this exact track inside the media; it has no sidecar to fall back to locally. */
        val isServerSelected: Boolean
            get() = containerTrackId != null || hlsRendition != null

        /** Whether a staged plan in [mode], with or without a sidecar, carries this exact server selection. */
        fun matchesServerSelectedPlan(mode: PlaybackSubtitleModeV3, hasSidecar: Boolean): Boolean = !hasSidecar && when {
            hlsRendition != null -> mode == PlaybackSubtitleModeV3.RENDER || mode == PlaybackSubtitleModeV3.CONVERT
            containerTrackId != null -> mode == PlaybackSubtitleModeV3.RENDER
            else -> false
        }
    }

    data class Downloaded(
        val downloadId: Int,
        val media: SubtitleMediaIdentity,
    ) : SubtitleIdentity

    data class LocalMedia3(val media: SubtitleMediaIdentity) : SubtitleIdentity
}

/**
 * A pick of a track the server places in the media (a native track or a
 * rendition) other than [committed]. Only the server can move its session
 * there, so such a pick never commits locally without a replan, even when it
 * switches on the playing stream.
 */
fun SubtitleIdentity.isServerPick(committed: SubtitleIdentity): Boolean =
    this is SubtitleIdentity.Embedded && isServerSelected && this != committed

/**
 * The identity a staged plan in [mode] commits for this server track. The
 * server may answer a sidecar pick by burning that track in (an ASS track on
 * an HLS transcode, which declares no attached-font support); nothing is
 * mounted for it, so it commits as burn-in of the same track. A later replan
 * that leaves the transcode may hand it back as a sidecar, which commits as
 * that sidecar again.
 */
fun SubtitleIdentity.deliveredAs(mode: PlaybackSubtitleModeV3): SubtitleIdentity = when {
    this is SubtitleIdentity.ServerSidecar && mode == PlaybackSubtitleModeV3.BURN_IN ->
        SubtitleIdentity.ServerBurnIn(serverIndex, media)
    this is SubtitleIdentity.ServerBurnIn &&
        (mode == PlaybackSubtitleModeV3.RENDER || mode == PlaybackSubtitleModeV3.CONVERT) ->
        SubtitleIdentity.ServerSidecar(serverIndex, media)
    else -> this
}

/**
 * Whether this row or pick (the receiver) is what [committed] plays: the same
 * identity, or the sidecar row whose pick the server burned in
 * ([deliveredAs]). Compare a row or pick with the committed identity through
 * this, not `==`.
 */
fun SubtitleIdentity.playsAs(committed: SubtitleIdentity): Boolean =
    this == committed ||
        this is SubtitleIdentity.ServerSidecar && deliveredAs(PlaybackSubtitleModeV3.BURN_IN) == committed

data class SubtitleMediaIdentity(
    val trackId: String? = null,
    val label: String? = null,
    val language: String? = null,
    val codecFamily: String? = null,
    val forced: Boolean? = null,
    val hearingImpaired: Boolean? = null,
)

data class CommittedSubtitle(
    val identity: SubtitleIdentity,
    val audioTrackIndex: Int? = null,
    val qualityPreference: String? = null,
    /**
     * Whether the AUDIO was what this commit changed.
     *
     * Every commit carries the current audio index, including one that only
     * changed subtitles — so the index alone cannot say whether the viewer
     * chose that audio or merely happens to be listening to it. Callers that
     * persist an audio preference need the difference.
     */
    val audioPreferenceSpecified: Boolean = false,
    /** This quality came from the viewer's menu, so its bitrate follows a reload. */
    val qualityFromMenu: Boolean = false,
)

data class PendingSubtitle(
    val identity: SubtitleIdentity,
    val generation: Long,
    val audioTrackIndex: Int?,
    val qualityPreference: String?,
    val audioPreferenceSpecified: Boolean = false,
    val qualityPreferenceSpecified: Boolean = false,
    val qualityFromMenu: Boolean = false,
)

data class SubtitleTransitionState(
    val committed: CommittedSubtitle,
    val pending: PendingSubtitle?,
    val nextGeneration: Long,
) {
    companion object {
        fun committed(
            identity: SubtitleIdentity,
            audioTrackIndex: Int? = null,
            qualityPreference: String? = null,
        ): SubtitleTransitionState = SubtitleTransitionState(
            committed = CommittedSubtitle(
                identity = identity,
                audioTrackIndex = audioTrackIndex,
                qualityPreference = qualityPreference,
            ),
            pending = null,
            nextGeneration = 1L,
        )
    }
}

data class StagedSubtitleCandidate(val id: String)

sealed interface SubtitleTransitionEvent

data class SelectSubtitle(val identity: SubtitleIdentity) : SubtitleTransitionEvent

data class UpdateAudioPreference(val audioTrackIndex: Int?) : SubtitleTransitionEvent

data class UpdateQualityPreference(
    val qualityPreference: String?,
    val fromMenu: Boolean = false,
) : SubtitleTransitionEvent

data class StagedSubtitleValidated(
    val generation: Long,
    val candidate: StagedSubtitleCandidate,
) : SubtitleTransitionEvent

data class StagedSubtitleFailed(
    val generation: Long,
    val message: String,
) : SubtitleTransitionEvent

data class SubtitleContentReset(
    val committedIdentity: SubtitleIdentity = SubtitleIdentity.Off,
) : SubtitleTransitionEvent

sealed interface SubtitleTransitionEffect

data class StageSubtitleReplan(
    val pending: PendingSubtitle,
) : SubtitleTransitionEffect

data class CommitStagedSubtitleReplan(
    val generation: Long,
    val candidate: StagedSubtitleCandidate,
    val committed: CommittedSubtitle,
) : SubtitleTransitionEffect

data class DiscardStagedSubtitleReplan(
    val candidate: StagedSubtitleCandidate,
) : SubtitleTransitionEffect

data class ApplyLocalSubtitleSelection(
    val committed: CommittedSubtitle,
) : SubtitleTransitionEffect

data class PersistSubtitleSelection(
    val committed: CommittedSubtitle,
) : SubtitleTransitionEffect

data class ReportSubtitleTransitionFailure(
    val message: String,
) : SubtitleTransitionEffect

data class SubtitleTransitionResult(
    val state: SubtitleTransitionState,
    val effects: List<SubtitleTransitionEffect>,
)

fun reduceSubtitleTransition(
    state: SubtitleTransitionState,
    event: SubtitleTransitionEvent,
): SubtitleTransitionResult = when (event) {
    is SelectSubtitle -> state.select(event.identity)
    is UpdateAudioPreference -> state.stageLatest(
        identity = state.pending?.identity ?: state.committed.identity,
        audioTrackIndex = event.audioTrackIndex,
        qualityPreference = state.effectiveQualityPreference(),
        audioPreferenceSpecified = true,
        qualityPreferenceSpecified = state.pending?.qualityPreferenceSpecified ?: false,
    )
    is UpdateQualityPreference -> state.stageLatest(
        identity = state.pending?.identity ?: state.committed.identity,
        audioTrackIndex = state.effectiveAudioTrackIndex(),
        qualityPreference = event.qualityPreference,
        audioPreferenceSpecified = state.pending?.audioPreferenceSpecified ?: false,
        qualityPreferenceSpecified = true,
        qualityFromMenu = event.fromMenu,
    )
    is StagedSubtitleValidated -> state.validate(event)
    is StagedSubtitleFailed -> state.fail(event)
    is SubtitleContentReset -> SubtitleTransitionResult(
        state = SubtitleTransitionState.committed(event.committedIdentity).copy(
            nextGeneration = state.nextGeneration + 1,
        ),
        effects = emptyList(),
    )
}

private fun SubtitleTransitionState.select(identity: SubtitleIdentity): SubtitleTransitionResult {
    val audioTrackIndex = effectiveAudioTrackIndex()
    val qualityPreference = effectiveQualityPreference()
    if (identity.requiresClientMount() && pending.hasServerPreferenceMutation()) {
        return stageLatest(
            identity = identity,
            audioTrackIndex = audioTrackIndex,
            qualityPreference = qualityPreference,
            audioPreferenceSpecified = pending?.audioPreferenceSpecified == true,
            qualityPreferenceSpecified = pending?.qualityPreferenceSpecified == true,
        )
    }
    if (identity.requiresClientMount()) {
        val updated = CommittedSubtitle(
            identity = identity,
            audioTrackIndex = audioTrackIndex,
            qualityPreference = qualityPreference,
            audioPreferenceSpecified = pending?.audioPreferenceSpecified == true,
            qualityFromMenu = committed.qualityFromMenu,
        )
        return SubtitleTransitionResult(
            state = copy(
                committed = updated,
                pending = null,
                nextGeneration = nextGeneration + 1,
            ),
            effects = listOf(
                ApplyLocalSubtitleSelection(updated),
                PersistSubtitleSelection(updated),
            ),
        )
    }
    return stageLatest(
        identity = identity,
        audioTrackIndex = audioTrackIndex,
        qualityPreference = qualityPreference,
        audioPreferenceSpecified = pending?.audioPreferenceSpecified ?: false,
        qualityPreferenceSpecified = pending?.qualityPreferenceSpecified ?: false,
    )
}

private fun SubtitleIdentity.requiresClientMount(): Boolean =
    this is SubtitleIdentity.LocalMedia3 || this is SubtitleIdentity.Downloaded

private fun PendingSubtitle?.hasServerPreferenceMutation(): Boolean =
    this?.audioPreferenceSpecified == true || this?.qualityPreferenceSpecified == true

private fun SubtitleTransitionState.stageLatest(
    identity: SubtitleIdentity,
    audioTrackIndex: Int?,
    qualityPreference: String?,
    audioPreferenceSpecified: Boolean,
    qualityPreferenceSpecified: Boolean,
    qualityFromMenu: Boolean = pending?.qualityFromMenu ?: committed.qualityFromMenu,
): SubtitleTransitionResult {
    val latest = PendingSubtitle(
        identity = identity,
        generation = nextGeneration,
        audioTrackIndex = audioTrackIndex,
        qualityPreference = qualityPreference,
        audioPreferenceSpecified = audioPreferenceSpecified,
        qualityPreferenceSpecified = qualityPreferenceSpecified,
        qualityFromMenu = qualityFromMenu,
    )
    return SubtitleTransitionResult(
        state = copy(
            pending = latest,
            nextGeneration = nextGeneration + 1,
        ),
        effects = listOf(StageSubtitleReplan(latest)),
    )
}

private fun SubtitleTransitionState.effectiveAudioTrackIndex(): Int? =
    if (pending != null) pending.audioTrackIndex else committed.audioTrackIndex

private fun SubtitleTransitionState.effectiveQualityPreference(): String? =
    if (pending != null) pending.qualityPreference else committed.qualityPreference

private fun SubtitleTransitionState.validate(
    event: StagedSubtitleValidated,
): SubtitleTransitionResult {
    val latest = pending
    if (latest == null || latest.generation != event.generation) {
        return SubtitleTransitionResult(
            state = this,
            effects = listOf(DiscardStagedSubtitleReplan(event.candidate)),
        )
    }

    val updated = CommittedSubtitle(
        identity = latest.identity,
        audioTrackIndex = latest.audioTrackIndex,
        qualityPreference = latest.qualityPreference,
        audioPreferenceSpecified = latest.audioPreferenceSpecified,
        qualityFromMenu = latest.qualityFromMenu,
    )
    return SubtitleTransitionResult(
        state = copy(committed = updated, pending = null),
        effects = listOf(
            CommitStagedSubtitleReplan(
                generation = latest.generation,
                candidate = event.candidate,
                committed = updated,
            ),
            PersistSubtitleSelection(updated),
        ),
    )
}

private fun SubtitleTransitionState.fail(
    event: StagedSubtitleFailed,
): SubtitleTransitionResult {
    val latest = pending
    if (latest == null || latest.generation != event.generation) {
        return SubtitleTransitionResult(this, emptyList())
    }
    return SubtitleTransitionResult(
        state = copy(pending = null),
        effects = listOf(ReportSubtitleTransitionFailure(event.message)),
    )
}
