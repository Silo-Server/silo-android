package org.siloserver.silo.watchtogether

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WatchPartyEntryRulesTest {
    @Test
    fun `web invitation links keep the base path`() {
        assertEquals(
            WatchPartyInvite.Link("https://media.example/silo", "Zq8vN3kR5tW1yB6cD9fG2hJ4"),
            parseWatchPartyInvite("https://media.example/silo/rooms/join?token=Zq8vN3kR5tW1yB6cD9fG2hJ4"),
        )
        assertEquals(
            WatchPartyInvite.Link("http://192.168.1.4:8096", "t"),
            parseWatchPartyInvite("http://192.168.1.4:8096/rooms/join?token=t"),
        )
    }

    @Test
    fun `app links match the Apple format and reject bad shapes`() {
        assertEquals(
            WatchPartyInvite.Link("https://media.example/silo", "tok"),
            parseWatchPartyInvite("silo://watch-party?server=https%3A%2F%2Fmedia.example%2Fsilo&token=tok"),
        )
        assertEquals(
            WatchPartyInvite.Link("https://media.example", "tok"),
            parseWatchPartyInvite("SILO://watch-party?server=https://media.example&token=tok"),
        )
        for (bad in listOf(
            "silo://watch-party?server=https://a&token=t&token=u",
            "silo://watch-party?token=t",
            "silo://watch-party?server=ftp://a&token=t",
            "silo://watch-party?server=https://user@a&token=t",
            "silo://invite?server=https://a&token=t",
            "silo://watch-party?server=https://a&token=",
            "https://a/rooms/join?code=ABCD1234",
            "https://a/rooms/join",
            "hello",
        )) {
            assertNull(parseWatchPartyInvite(bad), bad)
        }
    }

    @Test
    fun `the invitation link resolves against the server base path`() {
        assertEquals(
            "https://media.example/silo/rooms/join?token=t",
            watchPartyInviteUrl("https://media.example/silo/", "/rooms/join?token=t"),
        )
        assertNull(watchPartyInviteUrl("https://a", "https://evil/rooms/join?token=t"))
    }
}
