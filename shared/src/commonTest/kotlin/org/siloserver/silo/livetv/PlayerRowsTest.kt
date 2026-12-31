package org.siloserver.silo.livetv

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerRowsTest {
    private object NoRecent : RecentChannelIds {
        override fun load() = emptyList<String>()
        override fun save(ids: List<String>) = Unit
    }

    @Test
    fun theRowAroundAChannelIsReadAgainAfterOneThatHasNone() = runTest {
        val api = FakeLiveTvApi().apply {
            collectionItems = emptyList()
            onNowAnswer = { ApiResult.Success(onNowPage(listOf(onNowItem("1", "a"), onNowItem("2", "b")))) }
        }
        val store = LiveTvStore(api, FakeLiveTvSettings(), backgroundScope, { T0 + testScheduler.currentTime }, noFrames)
        val rows = PlayerRows(store, NoRecent, backgroundScope)
        fun play(id: String, group: String?) {
            rows.refresh(tvChannel(id).copy(group = group))
            runCurrent()
        }

        play("1", "News")
        assertEquals(listOf("1", "2"), rows.state.value.neighbours?.items?.map { it.channel.id })
        play("3", null)
        assertNull(rows.state.value.neighbours)
        play("1", "News")
        assertEquals(listOf("1", "2"), rows.state.value.neighbours?.items?.map { it.channel.id })

        // Opening the controls again asks for nothing while the row holds.
        val asked = api.count("on-now")
        play("1", "News")
        assertEquals(asked, api.count("on-now"))
    }
}
