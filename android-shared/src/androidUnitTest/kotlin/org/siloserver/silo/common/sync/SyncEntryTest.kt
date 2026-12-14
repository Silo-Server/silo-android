package org.siloserver.silo.common.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
        val device = Json.parseToJsonElement("""{"id":"tv","tv_bindings":[
            {"server_id":"studio","account_id":"alex","join_id":"old"},
            {"server_id":"studio","account_id":"sam","join_id":"now"}]}""").jsonObject
        val accounts = listOf(SyncAccount("studio", "alex", "Studio", "Alex"), SyncAccount("studio", "sam", "Studio", "Sam"))
        val local = emptyBody.set("server_id", "home").set("account_id", "sara").set("join_id", EARLIEST).set("binding", "local")
        val rejected = local.set("binding", "failed").set("account_id", "denied")
        val uncertain = local.set("binding", "pending").set("account_id", "unknown")
        val mixed = device.with("tv_bindings" to JsonArray(device.rows("tv_bindings") + listOf(local, rejected, uncertain)))
        val saved = listOf(SyncAccount("home", "sara", "Home", "Sara"))
        val receipts = emptyBody.set("id", "tv").with("bindings" to JsonArray(listOf(
            local.set("state", "signedIn"), rejected.set("state", "failed"),
            uncertain.set("state", "pending").set("label", "Pending · Home"),
        )))
        val recovery = emptyBody.set("id", "tv").with("confirmed" to JsonArray(listOf(
            device.rows("tv_bindings").last().set("label", "Sam · Studio"),
        )))
        val state = emptyBody.replaceRow("tv_receipts", receipts).replaceRow("pending_tv_inboxes", recovery)
        val access = state.tvAccess(mixed, doc, accounts, saved)
        assertEquals(listOf("Sam · Studio", "Sara · Home"), access.confirmed)
        assertEquals(listOf("Pending · Home"), access.uncertain)
        assertEquals(listOf("Sam · Studio"), emptyBody.tvAccess(device, doc, accounts, saved).uncertain)
    }
}
