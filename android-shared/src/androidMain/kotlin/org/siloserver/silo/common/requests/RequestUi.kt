package org.siloserver.silo.common.requests

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestDisplayState
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.RequestProgress
import org.siloserver.silo.model.request.RequestSelection
import org.siloserver.silo.model.request.RequestStatusTint
import org.siloserver.silo.model.request.RequestStep
import org.siloserver.silo.model.request.RequestTargetSummary
import org.siloserver.silo.model.request.requestReasonText
import org.siloserver.silo.model.request.requestStatusWithDetail
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text

/**
 * The request status colors, shared by phone and TV and matching the Apple
 * clients. Status text stays monochrome; the dot and the current stage are the
 * only chromatic elements.
 */
object RequestColors {
    val Amber = Color(0xFFF59E0B)
    val Sky = Color(0xFF38BDF8)
    val Emerald = Color(0xFF34D399)
    val Rose = Color(0xFFFB7185)
}

fun RequestStatusTint.color(neutral: Color): Color = when (this) {
    RequestStatusTint.Amber -> RequestColors.Amber
    RequestStatusTint.Sky -> RequestColors.Sky
    RequestStatusTint.Emerald -> RequestColors.Emerald
    RequestStatusTint.Rose -> RequestColors.Rose
    RequestStatusTint.Neutral -> neutral
}

/**
 * Four-segment stage track: steps behind the request are solid, the step it's
 * on carries the status tint, and the rest stay dim.
 */
@Composable
fun RequestStageTrack(
    progress: RequestProgress,
    modifier: Modifier = Modifier,
    height: Dp = 4.dp,
    doneColor: Color = Color(0xFFEDEDED).copy(alpha = 0.82f),
    restColor: Color = Color.White.copy(alpha = 0.14f),
) {
    val description = progress.longText.text()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(height),
    ) {
        RequestStep.entries.forEach { step ->
            val fill = when {
                step == progress.currentStep -> progress.tint.color(restColor)
                step.ordinal < progress.completedSteps -> doneColor
                else -> restColor
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(height)
                    .background(fill, RoundedCornerShape(50)),
            )
        }
    }
}

/**
 * The current resources for [RequestRowCopy], read again after an in-place
 * app language change.
 */
@Composable
@ReadOnlyComposable
fun requestResources(): Resources {
    LocalConfiguration.current // recompose on a language change
    return LocalContext.current.resources
}

/** Row and caption copy shared by the phone list and the TV preview panel. */
object RequestRowCopy {
    // Built per use: this object outlives an in-place app language change.
    private val dayFormat get() = LocaleFormat.dateFormatter("MMMd", "MMM d")
    private val timeFormat get() = LocaleFormat.dateFormatter("jmm", "h:mm a")

    @StringRes
    fun mediaTypeLabel(mediaType: String): Int = when (mediaType) {
        RequestMediaType.Movie -> R.string.requests_mediaType_movie
        RequestMediaType.Series -> R.string.requests_mediaType_series
        else -> R.string.requests_mediaType_unknown
    }

    /** "Sep 24" for a server timestamp, or null when it can't be read. */
    fun day(timestamp: String?): String? = format(timestamp, dayFormat)

    /** "Sep 10 at 8:50 AM", for the detail page's step timestamps. */
    fun stamp(resources: Resources, timestamp: String?): String? {
        val day = format(timestamp, dayFormat) ?: return null
        val time = format(timestamp, timeFormat) ?: return null
        return resources.getString(R.string.requests_stepTime, day, time)
    }

    /** "4K" for a version token; blank for one this app doesn't know. */
    fun version(resources: Resources, version: String): String = when (version) {
        "standard" -> R.string.requests_plan_standard
        "uhd" -> R.string.requests_plan_uhd
        "both" -> R.string.requests_plan_both
        "automatic" -> R.string.requests_plan_automatic
        else -> null
    }?.let(resources::getString).orEmpty()

    /** "4K + Standard": the version and what it includes, or the names of the provider result it stands for. */
    fun copies(resources: Resources, version: String?, included: List<String>, resultLabels: List<String>): String =
        resultLabels.ifEmpty { (listOf(version.orEmpty()) + included).map { version(resources, it) } }
            .filter { it.isNotBlank() }.joinToString(" + ")

    /** "Season 1–3, 5"; blank when no seasons are named. */
    fun seasons(resources: Resources, seasons: List<Int>): String {
        val runs = seasons.distinct().sorted().fold(emptyList<IntRange>()) { runs, season ->
            if (runs.lastOrNull()?.last == season - 1) runs.dropLast(1).plusElement(runs.last().first..season) else runs.plusElement(season..season)
        }
        if (runs.isEmpty()) return ""
        val numbers = runs.joinToString(", ") { run ->
            listOf(run.first, run.last).distinct().joinToString("–") { LocaleFormat.integer(it) }
        }
        return resources.getString(R.string.detail_season, numbers)
    }

    /** "4K · Season 1": which of a title's requests this is, for rows and actions; blank when nothing sets it apart. */
    fun selection(resources: Resources, record: MediaRequest): String = joined(
        copies(resources, record.requestedVersion, record.includedVersions, record.resultLabels),
        seasons(resources, record.seasons),
    )

    fun selection(resources: Resources, selection: RequestSelection): String = joined(
        copies(resources, selection.version, emptyList(), selection.resultLabels),
        seasons(resources, selection.seasons),
    )

    /** The parts that say something, as one line. */
    fun joined(vararg parts: String): String = parts.filter { it.isNotBlank() }.joinToString(" · ")

    /** "Movie · 4K · Requested Sep 24", or "Movie · 4K · Added Sep 13" once it landed. */
    fun meta(resources: Resources, record: MediaRequest, progress: RequestProgress): String {
        val kind = joined(resources.getString(mediaTypeLabel(record.mediaType)), selection(resources, record))
        if (progress.display == RequestDisplayState.InLibrary) {
            day(record.completedAt)?.let { return "$kind · ${resources.getString(R.string.requests_addedOn, it)}" }
        }
        return day(record.createdAt)?.let { "$kind · ${resources.getString(R.string.requests_requestedOn, it)}" } ?: kind
    }

    /**
     * The status line under the stage track: the long label, plus the
     * per-quality summary while in flight or the reason when stuck.
     */
    fun status(record: MediaRequest, progress: RequestProgress): UiText {
        if (record.targets.any { it.closed }) RequestTargetSummary.text(record.targets)?.let { return it }
        val display = progress.display
        if (display is RequestDisplayState.NeedsAttention) {
            requestReasonText(display.reason)?.let { return requestStatusWithDetail(progress.longText, it) }
        }
        if (display == RequestDisplayState.OnTheWay) {
            RequestTargetSummary.text(record.targets)?.let { return requestStatusWithDetail(progress.longText, it) }
        }
        return progress.longText
    }

    private fun format(timestamp: String?, formatter: DateTimeFormatter): String? {
        val value = timestamp?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { formatter.format(Instant.parse(value).atZone(ZoneId.systemDefault())) }.getOrNull()
    }
}
