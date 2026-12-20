package org.siloserver.silo.android.ui.util

import org.siloserver.silo.common.ui.eligibleResumePosition
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.section.SectionItem

fun playbackResumePosition(positionSeconds: Double?, durationSeconds: Double?): Double? =
    eligibleResumePosition(positionSeconds, durationSeconds)

fun playbackResumePosition(userData: LeafItemUserData?): Double? =
    playbackResumePosition(
        positionSeconds = userData?.positionSeconds,
        durationSeconds = userData?.durationSeconds,
    )

fun playbackResumePosition(item: SectionItem): Double? =
    playbackResumePosition(
        positionSeconds = item.positionSeconds,
        durationSeconds = item.durationSeconds,
    )

fun playbackResumePosition(episode: EpisodeListItem): Double? =
    playbackResumePosition(
        positionSeconds = episode.userData?.positionSeconds,
        durationSeconds = episode.userData?.durationSeconds,
    )
