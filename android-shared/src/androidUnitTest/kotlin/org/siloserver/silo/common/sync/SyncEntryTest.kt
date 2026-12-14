package org.siloserver.silo.common.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.siloserver.silo.model.server.AccountEntry

class SyncEntryTest {
    private val first = AccountEntry("one", "studio", "alex")
    private val second = AccountEntry("two", "studio", "sam")
    private val prior = AccountEntry("existing", "home", "alex")
    private val saved = listOf(prior, first, second)

    @Test
    fun partialRestoreSelectsTheFirstWorkingLoginAndRespectsExistingChoices() {
        assertNull(restoreSelection(null, emptyList(), null, emptyList()))
        assertNull(restoreSelection(null, listOf(second), second, saved))
        val results = listOf(first, second)
        assertEquals(first, restoreSelection(null, results, second, saved))
        assertEquals(prior, restoreSelection(prior, results, second, saved))
        assertEquals(first, restoreSelection(prior.copy(needsSignIn = true), results, second, saved))
        assertNull(restoreSelection(null, results, prior, saved))
        assertNull(restoreSelection(null, results, second, listOf(first.copy(serverUserId = "new"), second)))
        assertNull(restoreSelection(null, results, second, listOf(first.copy(needsSignIn = true), second)))
    }

    @Test
    fun tvReviewNamesOnlyBoundAccountsFromTheCurrentJoin() {
        val doc = Json.parseToJsonElement("""{"servers":[{"server_id":"studio","accounts":[
            {"account_id":"alex","added_at":"new"},{"account_id":"sam","added_at":"now"}]}]}""").jsonObject
        val device = Json.parseToJsonElement("""{"tv_bindings":[
            {"server_id":"studio","account_id":"alex","join_id":"old"},
            {"server_id":"studio","account_id":"sam","join_id":"now"}]}""").jsonObject
        val accounts = listOf(SyncAccount("studio", "alex", "Studio", "Alex"), SyncAccount("studio", "sam", "Studio", "Sam"))
        assertEquals(listOf("Sam · Studio"), device.tvMemberships(doc, accounts))
    }
}
