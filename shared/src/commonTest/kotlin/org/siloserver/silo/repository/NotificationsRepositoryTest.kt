package org.siloserver.silo.repository

import org.siloserver.silo.model.notifications.NotificationCapability
import org.siloserver.silo.model.notifications.NotificationListResponse
import org.siloserver.silo.model.notifications.NotificationPreferences
import org.siloserver.silo.model.notifications.NotificationPreferencesUpdate
import org.siloserver.silo.model.notifications.NotificationRow
import org.siloserver.silo.model.notifications.NotificationSyncResponse
import org.siloserver.silo.model.notifications.UnreadCountResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.NotificationRealtimeEvent
import org.siloserver.silo.network.api.NotificationsApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NotificationsRepositoryTest {

    private fun row(
        id: String,
        createdAt: String,
    ) = NotificationRow(
        id = id,
        rawType = "episode.available",
        profileId = "p",
        reasonFlags = JsonObject(emptyMap()),
        createdAt = createdAt,
    )

    private class FakeNotificationsApi : NotificationsApi {
        var listResponse: ApiResult<NotificationListResponse> =
            ApiResult.Success(NotificationListResponse())

        override suspend fun list(limit: Int, unreadOnly: Boolean, before: String?) = listResponse
        override suspend fun sync(since: String?, limit: Int) =
            ApiResult.Success(NotificationSyncResponse())
        override suspend fun get(id: String) = ApiResult.Success(
            NotificationRow(id, "episode.available", "p", createdAt = ""),
        )
        override suspend fun unreadCount() = ApiResult.Success(UnreadCountResponse(0))
        override suspend fun markRead(id: String) = ApiResult.Success(Unit)
        override suspend fun markAllRead(through: String) = ApiResult.Success(Unit)
        override suspend fun getPreferences() = ApiResult.Success(NotificationPreferences())
        override suspend fun updatePreferences(update: NotificationPreferencesUpdate) = getPreferences()
        override suspend fun capability() = ApiResult.Success(NotificationCapability())
    }

    @Test
    fun `loadMore appends the next page and dedupes`() = kotlinx.coroutines.test.runTest {
        val api = FakeNotificationsApi().apply {
            listResponse = ApiResult.Success(
                NotificationListResponse(
                    notifications = listOf(row("a", "2026-06-12T09:00:00Z")),
                    nextCursor = "cur-1",
                ),
            )
        }
        val repo = NotificationsRepository(api)
        repo.refresh()
        api.listResponse = ApiResult.Success(
            NotificationListResponse(
                notifications = listOf(
                    row("a", "2026-06-12T09:00:00Z"), // duplicate of page 1
                    row("z", "2026-06-12T07:00:00Z"),
                ),
                nextCursor = null,
            ),
        )
        repo.loadMore("cur-1")
        assertEquals(listOf("a", "z"), repo.rows.value.map { it.id })
        assertEquals(null, repo.nextCursor.value)
    }

    @Test
    fun `connectRealtime resumes after a stale-profile refusal once the profile is re-verified`() =
        kotlinx.coroutines.test.runTest {
            val api = FakeNotificationsApi()
            var connectCount = 0
            val realtime = object : org.siloserver.silo.network.NotificationsRealtimeClient {
                override fun connect(): kotlinx.coroutines.flow.Flow<NotificationRealtimeEvent> {
                    connectCount++
                    return if (connectCount == 1) {
                        // The ticket mint was refused: the profile token is stale.
                        kotlinx.coroutines.flow.flowOf(NotificationRealtimeEvent.Closed("ticket_error_403"))
                    } else {
                        kotlinx.coroutines.flow.flow { awaitCancellation() }
                    }
                }
            }
            val repo = NotificationsRepository(api, realtimeFactory = { realtime })
            val job = repo.connectRealtime(this)
            testScheduler.advanceTimeBy(60_000L)
            kotlinx.coroutines.yield()
            assertEquals(1, connectCount)
            assertTrue(repo.realtimeFatal.value)

            // Re-entering the PIN (or picking another profile) resets the
            // repository, which is the identity change the loop waits for.
            repo.reset()
            testScheduler.runCurrent()

            assertEquals(2, connectCount, "the loop must reconnect with a fresh ticket")
            assertFalse(repo.realtimeFatal.value)
            job.cancel()
        }
}
