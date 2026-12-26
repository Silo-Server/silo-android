package org.siloserver.silo.iptv

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class XtreamModelsAndM3uTest {
    @Test
    fun parsesLossyXtreamPayloadsWithoutFailingWholeLineup() {
        val accountJson = """
            {
              "user_info": {
                "auth": "1",
                "status": "Active",
                "exp_date": "1800000000",
                "is_trial": 0,
                "active_cons": "1",
                "max_connections": 2
              },
              "server_info": {
                "timezone": "Europe/London",
                "timestamp_now": 1798268400
              }
            }
        """.trimIndent()
        val info = XtreamJsonParser.parseAccountInfo(accountJson)
        assertTrue(info.isAuthenticated)
        assertEquals(1, info.activeConnections)
        assertEquals(2, info.maxConnections)
        assertEquals("Europe/London", info.serverTimeZone)
        assertEquals(1_800_000_000_000L, info.expiresAtEpochMs)

        val streamsJson = """
            [
              {"num": "101", "name": "BBC One HD", "stream_id": 101, "stream_icon": "https://img/bbc1.png", "epg_channel_id": "bbc1.uk", "category_id": 10, "tv_archive": "1", "tv_archive_duration": 7, "is_adult": 0},
              {"num": 102, "name": "Broken Missing StreamId"},
              {"num": 103, "name": "ITV1 HD", "stream_id": "103", "category_id": "10", "tv_archive": 0, "is_adult": false}
            ]
        """.trimIndent()
        val streams = XtreamJsonParser.parseLiveStreams(streamsJson)
        assertEquals(2, streams.size)
        assertEquals(101, streams[0].streamId)
        assertTrue(streams[0].hasArchive)
        assertEquals(7, streams[0].archiveDays)
        assertEquals(103, streams[1].streamId)
        assertFalse(streams[1].hasArchive)

        val b64Title = Base64.getEncoder().encodeToString("Breakfast".toByteArray())
        val b64Desc = Base64.getEncoder().encodeToString("Morning news".toByteArray())
        val epgJson = """
            {
              "epg_listings": [
                {"title": "$b64Title", "description": "$b64Desc", "start_timestamp": "1798264800", "stop_timestamp": 1798275600, "has_archive": 1}
              ]
            }
        """.trimIndent()
        val listings = XtreamJsonParser.parseEpgListings(epgJson)
        assertEquals(1, listings.size)
        assertEquals("Breakfast", listings[0].title)
        assertEquals("Morning news", listings[0].description)
        assertTrue(listings[0].hasArchive)
    }

    @Test
    fun parsesM3uPlaylistWithHeadersAndFiltersOutVodUrls() {
        val m3u = """
            #EXTM3U url-tvg="https://epg.example/guide.xml.gz"
            #EXTINF:-1 tvg-id="bbc1.uk" tvg-name="BBC One" tvg-chno="101" tvg-logo="https://img/bbc1.png" group-title="UK | Entertainment" catchup="default" catchup-days="3",BBC One HD
            #EXTVLCOPT:http-user-agent=CustomAgent/2.0
            #EXTVLCOPT:http-referrer=https://ref.example/
            http://stream.example:8080/live/u/p/101.ts
            #EXTINF:-1 group-title="Movies",Some VOD Movie
            http://stream.example:8080/movie/u/p/999.mp4
            #EXTINF:-1 group-title="Series",Some Series Ep
            http://stream.example:8080/series/u/p/888.mkv
            #EXTINF:-1 tvg-id="sky.news",Sky News
            #EXTGRP:UK | News
            https://stream.example/hls/skynews.m3u8
        """.trimIndent()

        val result = M3uParser.parse(m3u)
        assertEquals("https://epg.example/guide.xml.gz", result.epgUrl)
        assertEquals(2, result.channels.size)

        val first = result.channels[0]
        assertEquals(101, first.number)
        assertEquals("BBC One HD", first.name)
        assertEquals("UK | Entertainment", first.groupName)
        assertEquals("bbc1.uk", first.epgChannelId)
        assertTrue(first.hasArchive)
        assertEquals(3, first.archiveDays)
        assertEquals("CustomAgent/2.0", first.userAgent)
        assertEquals("https://ref.example/", first.referrer)

        val second = result.channels[1]
        assertEquals("Sky News", second.name)
        assertEquals("UK | News", second.groupName)
        assertEquals(102, second.number)
    }

    @Test
    fun parsesXmltvTimestampsWithOffsets() {
        val utc = IptvGuideTimeline.parseXmltvTimestamp("20261226073000 +0000")
        val plusTwo = IptvGuideTimeline.parseXmltvTimestamp("20261226093000 +0200")
        val minusFive = IptvGuideTimeline.parseXmltvTimestamp("20261226023000 -0500")
        assertNotNull(utc)
        assertEquals(utc, plusTwo)
        assertEquals(utc, minusFive)
    }
}
