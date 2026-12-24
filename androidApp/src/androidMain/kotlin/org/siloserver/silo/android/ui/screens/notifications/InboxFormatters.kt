package org.siloserver.silo.android.ui.screens.notifications

import android.content.res.Resources
import androidx.annotation.StringRes
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.getStringWithNames
import org.siloserver.silo.model.notifications.NotificationType
import org.siloserver.silo.model.notifications.NotificationRow
import java.time.Instant
import java.time.ZoneId

/**
 * Card text, resolved when the card is drawn ([resolve]) so it follows an
 * in-place app language change.
 */
internal sealed interface InboxText {
    /** Server text shown as is: a title, or a type word derived from the wire type. */
    data class Plain(val text: String) : InboxText

    /** A catalog string with its arguments. */
    data class Resource(@StringRes val id: Int, val args: List<Any> = emptyList()) : InboxText

    /** A catalog string around server text, which is isolated in a right-to-left interface. */
    data class Named(@StringRes val id: Int, val name: String) : InboxText

    /** "S1E4 • The One": the episode tag (when both numbers are known) and its title. */
    data class Episode(val season: Int?, val episode: Int?, val title: String?) : InboxText

    /** An absolute "MMM d" date, for a row older than a week. */
    data class Date(val instant: Instant) : InboxText
}

internal fun InboxText.resolve(resources: Resources): String = when (this) {
    is InboxText.Plain -> text
    is InboxText.Resource -> resources.getString(id, *args.toTypedArray())
    is InboxText.Named -> resources.getStringWithNames(id, name)
    is InboxText.Episode -> {
        val tag = season?.let { s -> episode?.let { e -> resources.getString(CommonR.string.catalog_episodeTag, LocaleFormat.codeNumber(s), LocaleFormat.codeNumber(e)) } }
        listOfNotNull(tag, title).joinToString(" • ")
    }
    is InboxText.Date -> formatAbsoluteDate(instant)
}

/**
 * Presentation model for one inbox card. Pure: derived entirely from a
 * [NotificationRow] plus the current time, so it is fully unit-testable without
 * Compose. [isRich] picks the poster card vs. the posterless fallback card.
 */
internal data class InboxCardModel(
    val id: String,
    val isRich: Boolean,
    val title: InboxText,
    val subtitle: InboxText?,
    val posterUrl: String?,
    val posterThumbhash: String?,
    val relativeTime: InboxText?,
    val isUnread: Boolean,
    val targetContentId: String?,
)

/**
 * Folds a [NotificationRow] into an [InboxCardModel]. [now] is the reference
 * instant for the relative-time label (injected for deterministic tests).
 *
 * Episode rows render as a rich card (poster + series title + SxEy/episode
 * subtitle); every other type renders a posterless fallback card.
 * `watchlist.available` names the arrived title, and `request.approved` and
 * `request.declined` name the requested one; the rest — including
 * unrecognized types — use a friendly type label.
 */
internal fun inboxCardModel(row: NotificationRow, now: Instant): InboxCardModel {
    val isEpisode = row.type == NotificationType.EpisodeAvailable
    val isWatchlist = row.type == NotificationType.WatchlistAvailable
    val flags = row.reasonFlagsTyped
    val seriesTitle = row.seriesTitle.ifBlank { null }
    val episodeTitle = row.episodeTitle.ifBlank { null }
    val posterUrl = row.posterUrl.ifBlank { null }
    val posterThumbhash = row.posterThumbhash.ifBlank { null }

    val hasTag = row.seasonNumber != null && row.episodeNumber != null
    val subtitle = when {
        isEpisode -> InboxText.Episode(row.seasonNumber, row.episodeNumber, episodeTitle).takeIf { hasTag || episodeTitle != null }
        // The title already names the arrived item.
        isWatchlist -> null
        row.type == NotificationType.RequestDeclined -> flags.reason?.let(::requestDeclineReason)
        else -> (episodeTitle ?: seriesTitle)?.let(InboxText::Plain)
    }

    return InboxCardModel(
        id = row.id,
        isRich = isEpisode && (posterUrl != null || seriesTitle != null),
        title = when {
            isEpisode -> seriesTitle?.let(InboxText::Plain) ?: InboxText.Resource(CommonR.string.notifications_type_newEpisode)
            isWatchlist -> watchlistAvailableTitle(seriesTitle)
            row.type == NotificationType.RequestApproved -> requestApprovedTitle(flags.title)
            row.type == NotificationType.RequestDeclined -> requestDeclinedTitle(flags.title)
            else -> fallbackTitleForType(row.rawType)
        },
        subtitle = subtitle,
        posterUrl = posterUrl,
        posterThumbhash = posterThumbhash,
        relativeTime = relativeTime(row.createdAt, now),
        isUnread = !row.isRead,
        targetContentId = row.seriesId ?: row.episodeId ?: row.libraryId?.toString(),
    )
}

/** Title for a `watchlist.available` row; [seriesTitle] names the arrived movie or series. */
internal fun watchlistAvailableTitle(seriesTitle: String?): InboxText =
    seriesTitle?.let { InboxText.Resource(CommonR.string.notifications_type_watchlistAvailable, listOf(it)) }
        ?: InboxText.Resource(CommonR.string.notifications_type_watchlistAvailableUntitled)

/** Title for a `request.approved` row; [title] names the requested movie or series. */
internal fun requestApprovedTitle(title: String?): InboxText =
    title?.let { InboxText.Named(CommonR.string.notifications_type_requestApproved, it) }
        ?: InboxText.Resource(CommonR.string.web_notifications_inbox_requestApproved)

/** Title for a `request.declined` row; [title] names the requested movie or series. */
internal fun requestDeclinedTitle(title: String?): InboxText =
    title?.let { InboxText.Named(CommonR.string.notifications_type_requestDeclined, it) }
        ?: InboxText.Resource(CommonR.string.web_notifications_inbox_requestDeclined)

/** "Reason: <the admin's message>" for a declined request. */
internal fun requestDeclineReason(reason: String): InboxText =
    InboxText.Named(CommonR.string.web_requests_hub_reason, reason)

/** Friendly label for a wire `type` string, with a generic fallback. */
internal fun fallbackTitleForType(type: String): InboxText = when (type) {
    "request.fulfilled" -> InboxText.Resource(CommonR.string.notifications_type_requestFulfilled)
    "webhook.auto_disabled" -> InboxText.Resource(CommonR.string.notifications_type_webhookDisabled)
    else -> type.substringBefore('.')
        .replace('_', ' ')
        .replaceFirstChar { it.uppercase() }
        .takeIf { it.isNotBlank() }
        ?.let(InboxText::Plain)
        ?: InboxText.Resource(CommonR.string.notifications_type_generic)
}

/**
 * Relative-time label keyed off the row's ISO-8601 `created_at`. Buckets to
 * now/m/h/d up to a week, then an absolute "MMM d" date. Unparseable or future
 * timestamps degrade gracefully ("now" / null).
 */
internal fun relativeTime(createdAtIso: String, now: Instant): InboxText? {
    val createdAt = parseInstantOrNull(createdAtIso) ?: return null
    val delta = (now.epochSecond - createdAt.epochSecond).coerceAtLeast(0)
    return when {
        delta < 60 -> InboxText.Resource(CommonR.string.notifications_age_now)
        delta < 3_600 -> InboxText.Resource(CommonR.string.notifications_age_minutes, listOf((delta / 60).toInt()))
        delta < 86_400 -> InboxText.Resource(CommonR.string.notifications_age_hours, listOf((delta / 3_600).toInt()))
        delta < 7 * 86_400 -> InboxText.Resource(CommonR.string.notifications_age_days, listOf((delta / 86_400).toInt()))
        else -> InboxText.Date(createdAt)
    }
}

private fun parseInstantOrNull(iso: String): Instant? = try {
    Instant.parse(iso)
} catch (_: Exception) {
    null
}

private fun formatAbsoluteDate(instant: Instant): String =
    instant.atZone(ZoneId.systemDefault()).format(
        LocaleFormat.dateFormatter("MMMd", "MMM d"),
    )
