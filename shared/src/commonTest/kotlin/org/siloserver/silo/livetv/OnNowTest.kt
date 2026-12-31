package org.siloserver.silo.livetv

import org.siloserver.silo.model.livetv.ProgramMark
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowSlot
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.network.SiloJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class OnNowTest {
    // A page as the server writes it: a film with a summary, an episode whose
    // schedule text and summary both speak, a channel with nothing on, and
    // members this client does not know.
    private val fixture = """
        {"items":[
          {"channel":{"id":"ch-1","number":"1","name":"Movies","color":"indigo","logo_url":"https://silo.test/logo.webp","favorite":true,"listed":true},
           "now":{"program":{"id":"p1","channel_id":"ch-1","start_at":"2026-01-02T17:34:05.000Z","end_at":"2026-01-02T19:04:05.000Z","title":"The Glass Horizon","rating":"PG","is_new":true,"media_item_id":"movie:glass"},
                  "summary":{"media_item_id":"movie:glass","type":"movie","title":"The Glass Horizon","year":2024,"runtime":112,"content_rating":"PG-13","genres":["Science Fiction","Thriller"],
                             "overview":"An orbital array records echoes.","backdrop_url":"https://silo.test/b.webp","backdrop_thumbhash":"3OcRJYB4d3h/iIeHeEh3eIhw+j3A","zz_later":1}},
           "next":{"program":{"id":"p2","start_at":"2026-01-02T19:04:05.000Z","title":"The Long Voyage","media_item_id":"episode:voyage"},
                   "summary":{"media_item_id":"episode:voyage","type":"episode","title":"Landfall","series_title":"The Long Voyage","season_number":2,"episode_number":5}}},
          {"channel":{"id":"ch-2","name":"Quiet","color":"chartreuse"},"reason":"no_program"},
          {"channel":{"id":"ch-3","number":"3","name":"Series"},
           "now":{"program":{"id":"p3","start_at":"2026-01-02T18:00:00.000Z","end_at":"2026-01-02T18:30:00.000Z","title":"Calder Voyage","subtitle":"Episode 21","season_number":6,"episode_number":2,"rating":"TV-MA"}}}
        ],"page":{"has_more":false},"lineup_revision":"rev","server_time":"2026-01-02T18:04:05.000Z","timezone":"Europe/Berlin","utc_offsets":[{"from":"2026-01-02T17:00:00.000Z","utc_offset_seconds":3600}]}
    """.trimIndent()

    @Test
    fun aCardIsDrawnFromOneItemOfTheServersAnswer() {
        val page = SiloJson.decodeFromString(TvOnNowPage.serializer(), fixture)
        val onNow = page.onNow(T0)

        val film = onNow.items[0]
        assertEquals("indigo", film.channel.color)
        assertEquals("https://silo.test/logo.webp", film.channel.logoUrl)
        assertEquals(true, film.channel.favorite)
        val now = film.now!!
        assertEquals("The Glass Horizon", now.heading)
        // The catalog's rating outranks the schedule's stored one.
        assertEquals("PG-13", now.rating)
        assertEquals(112, now.summary?.runtime)
        assertEquals(true, now.program.isNew)
        assertEquals("3OcRJYB4d3h/iIeHeEh3eIhw+j3A", now.summary?.backdropThumbhash)
        // A third of the way through a ninety-minute slot at the server's instant.
        assertEquals(1f / 3f, now.progress(T0), 0.001f)
        assertEquals(0L, onNow.clockOffsetMs)
        // Up next is headed by the series, with the episode's own title beside it.
        assertEquals("The Long Voyage", film.next?.heading)
        assertEquals("Landfall", film.next?.episodeTitle)
        assertEquals(5, film.next?.episodeNumber)

        // Without a summary the schedule's own text draws the card.
        val episode = onNow.items[2].now!!
        assertEquals("Calder Voyage", episode.heading)
        assertEquals("Episode 21", episode.episodeTitle)
        assertEquals(6, episode.seasonNumber)
        assertEquals("TV-MA", episode.rating)
    }

    @Test
    fun aChannelWithNothingOnKeepsItsPlace() {
        val page = SiloJson.decodeFromString(TvOnNowPage.serializer(), fixture)
        val onNow = page.onNow(T0)

        assertEquals(listOf("ch-1", "ch-2", "ch-3"), onNow.items.map { it.channel.id })
        val quiet = onNow.items[1]
        assertNull(quiet.now)
        // Its end does not count toward the next read; the earliest is the episode's.
        assertEquals(T0 + 25 * MINUTE + 55_000, onNow.items.earliestChangeMs())
        assertNull(listOf(quiet).earliestChangeMs())
    }

    @Test
    fun aChannelWithoutAListingIsWatchableAndIsAskedAgainWhenOneMayBegin() {
        val hole = onNowItem("1", "hole", endMs = T0 + 40 * MINUTE).let { item ->
            item.copy(now = item.now!!.copy(program = item.now!!.program.copy(title = "Channel 1", listing = "none")))
        }
        val entry = onNowPage(listOf(hole)).onNow(T0).items.single()
        assertNull(entry.now)
        assertEquals(true, entry.noListing)
        assertEquals(T0 + 40 * MINUTE, entry.changesAtMs)
    }

    @Test
    fun aProgramThatIsOverMakesWayForTheNextOneOrForTheGapBeforeIt() {
        val item = onNowItem("1", "film", endMs = T0 + 20 * MINUTE).let {
            val slots = listOf(program("news", T0 + 25 * MINUTE, T0 + 30 * MINUTE), program("show", T0 + 30 * MINUTE, T0 + 60 * MINUTE))
            it.copy(next = TvOnNowSlot(slots[0]), upcoming = slots.map { slot -> TvOnNowSlot(slot) })
        }
        val entry = onNowPage(listOf(item)).onNow(T0).items.single()
        fun shows(minute: Int) = entry.at(T0 + minute * MINUTE).let { it.now?.program?.id to it.next?.program?.id }

        assertEquals("film" to "news", shows(19))
        assertEquals(null to "news", shows(20))
        assertEquals("news" to "show", shows(25))
        assertEquals("show" to null, shows(59))
        assertEquals(null to null, shows(60))
        // A clock a little behind the read must not take away what it says is on.
        assertEquals("film" to "news", shows(-60))
    }

    @Test
    fun aChannelWithNothingOnIsDueWhenItsNextProgramStarts() {
        val idle = onNowItem("idle", null).copy(
            next = TvOnNowSlot(program("soon", T0 + 3 * MINUTE, T0 + 30 * MINUTE)),
        )
        // The idle card changes first: its program starts before the film ends.
        assertEquals(T0 + 3 * MINUTE, onNowPage(listOf(idle, onNowItem("film", "f", endMs = T0 + 60 * MINUTE))).onNow(T0).items.earliestChangeMs())
    }

    @Test
    fun aProgramHasOneMarkAndIsLiveOnlyWhileItIsOn() {
        fun program(vararg marks: String) = SiloJson.decodeFromString<TvProgram>(
            """{"id":"p"${marks.joinToString("") { ",\"$it\":true" }}}""",
        )
        val match = program("is_live", "is_premiere", "is_new")
        assertEquals(ProgramMark.Live, match.mark(onAir = true))
        assertEquals(ProgramMark.Premiere, match.mark(onAir = false))
        assertEquals(ProgramMark.New, program("is_new").mark(onAir = true))
        assertNull(program("is_live").mark(onAir = false))
        assertNull(program().mark(onAir = true))

        val onNow = OnNowProgram(program("is_live"), null, startMs = 1_000, endMs = 2_000)
        assertEquals(listOf(null, ProgramMark.Live, null), listOf(999L, 1_000L, 2_000L).map(onNow::mark))
    }

    @Test
    fun aChannelMovesOnThroughWhatFollowsAndKeepsItsGaps() {
        fun item(upcoming: String) = SiloJson.decodeFromString(
            TvOnNowPage.serializer(),
            """{"items":[{"channel":{"id":"1","name":"One"},
                "now":{"program":{"id":"a","start_at":"${iso(T0)}","end_at":"${iso(T0 + 10 * MINUTE)}"}},
                "next":{"program":{"id":"b","start_at":"${iso(T0 + 10 * MINUTE)}","end_at":"${iso(T0 + 20 * MINUTE)}"}}$upcoming}],
                "lineup_revision":"rev","server_time":"${iso(T0)}"}""",
        ).onNow(T0).items.single()
        val entry = item(
            ""","upcoming":[{"program":{"id":"b","start_at":"${iso(T0 + 10 * MINUTE)}","end_at":"${iso(T0 + 20 * MINUTE)}"}},
                {"program":{"id":"c","start_at":"${iso(T0 + 30 * MINUTE)}","end_at":"${iso(T0 + 40 * MINUTE)}"}}]""",
        )
        fun shown(minute: Int, of: OnNowEntry = entry) = of.at(T0 + minute * MINUTE).let { it.now?.program?.id to it.next?.program?.id }
        assertEquals("a" to "b", shown(0))
        assertEquals("b" to "c", shown(10))
        assertEquals(null to "c", shown(25))
        assertEquals("c" to null, shown(30))
        assertEquals(null to null, shown(40))
        assertSame(entry, entry.at(T0))

        // A server from before the parameter still names the next one.
        val older = item("")
        assertEquals(listOf("b"), older.following.map { it.program.id })
        assertEquals("b" to null, shown(10, older))
    }
}
