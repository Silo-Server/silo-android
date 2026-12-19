package org.siloserver.silo.common.ui.issues

import org.siloserver.silo.issues.canReportPlayback
import androidx.compose.runtime.*
import kotlinx.coroutines.flow.StateFlow
import org.siloserver.silo.issues.IssuePlayer
import org.siloserver.silo.issues.playingSubject
import org.siloserver.silo.repository.PlaybackRepository

/** A solo report pauses once. Dismissal never resumes playback or changes room transport. */
@Composable
fun playbackReport(
    shown: IssuePlayer,
    live: StateFlow<IssuePlayer>,
    delay: StateFlow<Int>,
    playback: PlaybackRepository,
    pauseSolo: (() -> Unit)?,
): (() -> Unit)? {
    val issues = LocalIssues.current ?: return null
    val id = shown.sessionId ?: return null
    if (!shown.canReportPlayback) return null
    val owned by key(issues, id, shown.contentId) {
        produceState(false) { value = issues.owns(playback.controlOwner(id)?.first) }
    }
    if (!owned) return null
    return {
        // Freeze before a menu dismissal can move the position or advance the queue.
        val current = live.value
        if (current.sessionId == id && current.contentId == shown.contentId && playback.isSequenced(id)) {
            current.playingSubject(delay.value)?.let { subject ->
                if (!current.isPaused) pauseSolo?.invoke()
                issues.open(listOf(subject))
            }
        }
    }
}
