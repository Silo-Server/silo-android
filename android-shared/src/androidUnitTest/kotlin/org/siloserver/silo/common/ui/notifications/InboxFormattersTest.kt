package org.siloserver.silo.common.ui.notifications

import org.siloserver.silo.model.notifications.NotificationDisplay
import android.app.Application
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.notifications.NotificationRow
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class InboxFormattersTest {

    private val resources = ApplicationProvider.getApplicationContext<Application>().resources

    /** Card text as the card shows it in English; absent text shows as "". */
    private fun InboxText?.shown(): String = this?.resolve(resources).orEmpty()

    private val now = Instant.parse("2026-06-12T12:00:00Z")

    private fun row(
        id: String = "n1",
        rawType: String = "episode.available",
        seriesId: String? = null,
        episodeId: String? = null,
        libraryId: Int? = null,
        seriesTitle: String = "",
        episodeTitle: String = "",
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        posterUrl: String = "",
        posterThumbhash: String = "",
        createdAt: String = "2026-06-12T11:59:30Z",
        readAt: String? = null,
    ) = NotificationRow(
        id = id,
        rawType = rawType,
        profileId = "p1",
        libraryId = libraryId?.toString(),
        seriesId = seriesId,
        episodeId = episodeId,
        seriesTitle = seriesTitle,
        episodeTitle = episodeTitle,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        posterUrl = posterUrl,
        posterThumbhash = posterThumbhash,
        createdAt = createdAt,
        readAt = readAt,
    )

    @Test
    fun issueNoticeUsesTheReportAndNeverRecoversRedactedTitleOrNoteFromMedia() {
        val notice = row(rawType = "issue.reply", episodeId = "episode", seriesTitle = "Hidden").copy(
            display = NotificationDisplay("/issues/display"),
            reasonFlags = buildJsonObject {
                put("report_id", "report")
                put("issue_id", "group")
                put("target_kind", "season")
                put("title", "Series")
                put("season_number", 0)
                put("note", "Replaced")
            },
        )
        val card = inboxCardModel(notice, now)
        assertEquals("issues/report", card.issueRoute)
        assertNull(card.targetContentId)
        assertEquals("Series · Specials", card.title.shown())
        assertEquals("Admin replied: Replaced", card.subtitle.shown())
        val redacted = notice.copy(reasonFlags = buildJsonObject { put("note", "Hidden") })
        val receipt = inboxCardModel(redacted, now)
        assertEquals("issues/display", receipt.issueRoute)
        assertEquals("An issue you reported", receipt.title.shown())
        assertEquals("An admin replied to your issue", receipt.subtitle.shown())
        assertEquals("issues", inboxCardModel(redacted.copy(display = NotificationDisplay("/issues/../item")), now).issueRoute)
    }

    @Test
    fun episodeRowProducesRichUnreadCardWithSeriesTarget() {
        val model = inboxCardModel(
            row(
                rawType = "episode.available",
                seriesId = "series-1",
                episodeId = "ep-1",
                seriesTitle = "The Show",
                episodeTitle = "The One",
                seasonNumber = 1,
                episodeNumber = 4,
                posterUrl = "https://example/p.jpg",
            ),
            now,
        )

        assertTrue(model.isRich)
        assertEquals("The Show", model.title.shown())
        assertEquals("S1E4 • The One", model.subtitle.shown())
        assertEquals("series-1", model.targetContentId)
        assertTrue(model.isUnread)
    }

    @Test
    fun readRowIsNotUnread() {
        val model = inboxCardModel(
            row(readAt = "2026-06-12T11:59:45Z"),
            now,
        )
        assertFalse(model.isUnread)
    }

    @Test
    fun unknownTypeIsNotRichAndGetsGenericTitle() {
        val model = inboxCardModel(
            row(rawType = "system.maintenance", seriesTitle = "Ignored", posterUrl = "https://x/p.jpg"),
            now,
        )
        assertFalse(model.isRich)
        assertEquals("System", model.title.shown())
    }

    @Test
    fun watchlistAvailableNamesTheArrivedTitleAndOpensIt() {
        val model = inboxCardModel(
            row(rawType = "watchlist.available", seriesId = "movie-1", seriesTitle = "Dune"),
            now,
        )
        assertFalse(model.isRich)
        assertEquals("Dune is now available", model.title.shown())
        assertEquals(null, model.subtitle)
        assertEquals("movie-1", model.targetContentId)

        val untitled = inboxCardModel(row(rawType = "watchlist.available", seriesId = "movie-1"), now)
        assertEquals("A title on your watchlist is now available", untitled.title.shown())
    }

    @Test
    fun knownNonEpisodeTypesGetFriendlyTitles() {
        assertEquals("Request fulfilled", fallbackTitleForType("request.fulfilled").shown())
        assertEquals("Webhook disabled", fallbackTitleForType("webhook.auto_disabled").shown())
        assertEquals("Notification", fallbackTitleForType("").shown())
    }

    @Test
    fun episodeFallsBackToTargetWhenNoSeriesId() {
        val model = inboxCardModel(
            row(seriesId = null, episodeId = "ep-9"),
            now,
        )
        assertEquals("ep-9", model.targetContentId)

        val libModel = inboxCardModel(
            row(seriesId = null, episodeId = null, libraryId = 7),
            now,
        )
        assertEquals("7", libModel.targetContentId)
    }

    @Test
    fun episodeWithoutSeriesTitleUsesDefaultTitle() {
        val model = inboxCardModel(
            row(seriesTitle = "", posterUrl = "https://x/p.jpg"),
            now,
        )
        assertTrue(model.isRich)
        assertEquals("New episode available", model.title.shown())
    }

    @Test
    fun relativeTimeBuckets() {
        assertEquals("now", relativeTime("2026-06-12T11:59:30Z", now).shown())
        assertEquals("5m", relativeTime("2026-06-12T11:55:00Z", now).shown())
        assertEquals("2h", relativeTime("2026-06-12T10:00:00Z", now).shown())
        assertEquals("3d", relativeTime("2026-06-09T12:00:00Z", now).shown())
    }

    @Test
    fun relativeTimeOlderThanWeekIsAbsoluteDate() {
        // 10 days earlier -> "MMM d" absolute label, not a bucket.
        val label = relativeTime("2026-06-02T12:00:00Z", now).shown()
        assertFalse(label.endsWith("d") && label.length <= 4)
        assertTrue(label.isNotBlank())
    }

    @Test
    fun unparseableTimestampDegradesToEmpty() {
        assertEquals("", relativeTime("not-a-date", now).shown())
    }
}
