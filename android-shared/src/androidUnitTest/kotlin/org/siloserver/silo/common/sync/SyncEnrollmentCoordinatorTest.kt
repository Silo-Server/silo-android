package org.siloserver.silo.common.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry

class SyncEnrollmentCoordinatorTest {
    private val review: ReviewIdentity = { IdentityChoice.Cancel }
    private val server = ServerEntry("studio", "https://studio.example:8443", "Studio", verifiedServerId = "verified")
    private val other = server.copy(id = "other", url = "https://other.example")
    private val alice = AccountEntry("one", "studio", "alice", "Alice")
    private val bob = AccountEntry("two", "studio", "bob", "Bob")
    private val doc = initialList("device", "Android", stamp())
    private val rows = emptyBody.enrollmentRows(doc, listOf(alice, bob), listOf(server), emptySet())
    private fun login(row: EnrollmentRow, epoch: String = "epoch-${row.id}") = EnrollmentLogin(
        row.server, row.id, requireNotNull(row.user), row.verified, epoch, row.name, row.serverName, origin = row.origin,
    )

    private class Fixture {
        val list = EnrollmentList("device", "https://store.example", null)
        val log = mutableListOf<String>()
        var enroll: suspend (EnrollmentLogin, String?, String?, EnrollmentConflict?) -> Unit = { _, _, _, _ -> }
        var activate: suspend () -> Unit = { list.record = "enabled" }
        var profiles: suspend (EnrollmentMember, Boolean, Boolean, String?) -> EnrollmentProfileOutcome =
            { _, share, _, _ -> if (share) EnrollmentProfileOutcome.Synced else EnrollmentProfileOutcome.Separate }

        val actions = EnrollmentActions(
            enroll = { target, profile, pin, conflict, _ ->
                log += "enroll ${target.account}"
                enroll(target, profile, pin, conflict)
                EnrollmentMember(SyncAccount("verified", target.user, target.serverName, target.name), target, "join", list)
            },
            enable = { log += "activate"; activate() },
            enabled = { list.record != null },
            committed = { id -> list.lastCommitted?.takeIf { it.login.account == id } },
            profiles = { member, share, retry, pin ->
                log += "profiles ${member.login.account}"
                profiles(member, share, retry, pin)
            },
        )
    }

    private fun Fixture.coordinator(existing: Boolean = false) = SyncEnrollmentCoordinator(
        rows, rows.associate { it.id to login(it) }.toMutableMap(), list.record != null, existing, actions,
    )

    @Test fun activeUsableAliasWinsAndPairedOrIncompleteLoginsRemainVisible() {
        val alias = bob.copy(localAccountId = "alias", serverId = "other")
        val shared = bob.copy(localAccountId = "paired")
        val incomplete = alice.copy(localAccountId = "unknown", serverUserId = null)
        val expired = alice.copy(localAccountId = "old", needsSignIn = true)
        val accounts = listOf(alias, alice, bob, shared, incomplete, expired)
        fun plan(input: List<AccountEntry>) = emptyBody.enrollmentRows(doc, input, listOf(server, other), setOf("paired"))
            .orderedForEnrollment("two")
        val ordered = plan(accounts)
        assertEquals(ordered.map { it.id }, plan(accounts.reversed()).map { it.id })
        assertEquals(listOf("two", "one"), ordered.filter { it.eligible }.map { it.id })
        assertEquals("studio.example:8443", ordered.first().host)
        assertEquals(1, ordered.groupBy { it.group }.size)
        assertEquals(SyncMembershipStatus.Paired, ordered.single { it.id == "paired" }.status)
        assertEquals(SyncMembershipStatus.NeedsAttention, ordered.single { it.id == "unknown" }.status)
    }

    @Test fun verifiedAliasAndOnlyCurrentJoinDetermineMembership() {
        val account = emptyBody.set("account_id", "alice").set("added_at", "new")
        val member = emptyBody.set("server_id", "verified").with("accounts" to JsonArray(listOf(account)),
            "addresses" to JsonArray(listOf(emptyBody.set("url", server.url))))
        val book = doc.with("servers" to JsonArray(listOf(member)))
        val alias = alice.copy(serverId = other.id)
        fun status(join: String, entry: ServerEntry) = emptyBody.with("introductions" to emptyBody.with(
            "verified/alice" to emptyBody.set("join", join).set("status", "Offline"),
        )).enrollmentRows(book, listOf(alias), listOf(entry), emptySet()).single().status
        assertEquals(SyncMembershipStatus.Synced, status("old", other))
        assertEquals(SyncMembershipStatus.NeedsAttention, status("new", other))
        assertEquals(SyncMembershipStatus.NotSynced, status("new", other.copy(verifiedServerId = null)))
        assertEquals(SyncMembershipStatus.NotSynced, status("new", other.copy(url = server.url, verifiedServerId = "other")))
    }

    @Test fun partialSuccessActivatesOnceThenOnlyRetriesThePinOwner() = runTest {
        val f = Fixture()
        f.enroll = { target, profile, pin, _ ->
            if (target.account == "one" && (profile != "primary" || pin != "1234")) throw EnrollmentPinRequired("primary")
        }
        val session = f.coordinator()
        session.start(review)
        assertEquals(listOf("enroll one", "enroll two", "activate", "profiles two"), f.log)
        val progress = session.state.value
        assertTrue(progress.enabledHere)
        assertEquals(EnrollmentStep.Resolving, progress.step)
        assertEquals(MembershipOutcome.RequiresPin, progress.results.getValue("one").membership)
        session.retry(rows[0], "1234", review = review)
        assertEquals(EnrollmentStep.Backup, session.state.value.step)
        assertEquals(listOf("enroll one", "profiles one"), f.log.drop(4))
    }

    @Test fun emptyOrDeniedBatchCannotCreateAnEmptyListAndOptOutIsRespected() = runTest {
        val f = Fixture()
        f.enroll = { _, _, _, _ -> throw EnrollmentRefused(false) }
        val session = f.coordinator()
        rows.forEach { session.select(it, false) }
        session.start(review)
        assertTrue(f.log.isEmpty())
        session.select(rows[1], true)
        session.start(review)
        assertEquals(listOf("enroll two"), f.log)
        assertFalse(session.state.value.enabledHere)
        assertEquals(MembershipOutcome.Denied, session.state.value.results.getValue("two").membership)
        val existing = f.coordinator(existing = true)
        existing.start(review)
        assertTrue(existing.state.value.enabledHere)
        existing.finishResolution()
        assertEquals(EnrollmentStep.Backup, existing.state.value.step)
        f.enroll = { _, _, _, _ -> }
        val add = f.coordinator()
        add.useProfiles(false)
        add.start(review)
        assertTrue(add.state.value.results.values.all { it.profiles == EnrollmentProfileOutcome.Separate })
        assertEquals(EnrollmentStep.Completed, add.state.value.step)
    }

    @Test fun activationRetryNeverReenrollsAndCommittedProfileDeliveryRetriesIndependently() = runTest {
        val f = Fixture()
        f.activate = { throw IOException() }
        f.profiles = { member, _, retry, _ ->
            if (member.login.account == "one" && !retry) EnrollmentProfileOutcome.Unavailable else EnrollmentProfileOutcome.Synced
        }
        val session = f.coordinator()
        session.start(review)
        assertEquals(EnrollmentFailure.Retry, session.state.value.activationFailure)
        f.activate = { f.list.record = "committed" }
        session.retryActivation()
        assertEquals(EnrollmentStep.Resolving, session.state.value.step)
        session.retry(rows.first(), review = review)
        assertEquals(EnrollmentStep.Backup, session.state.value.step)
        assertEquals(listOf("enroll one", "enroll two", "activate", "activate", "profiles one", "profiles two", "profiles one"), f.log)
    }

    @Test fun renewalKeepsCommittedDeliveryAndRejectsTheWrongLogin() = runTest {
        val f = Fixture()
        f.enroll = { target, _, _, _ -> if (target.login == "epoch-one") throw EnrollmentRefused(true) }
        f.profiles = { member, share, retry, _ ->
            assertFalse(share)
            if (member.login.account == "two" && !retry) EnrollmentProfileOutcome.RequiresPin else EnrollmentProfileOutcome.Separate
        }
        val session = f.coordinator()
        session.useProfiles(false)
        session.start(review)
        val prior = session.renewal(rows.first())
        assertFailsWith<SyncReviewChanged> { session.resumed(prior, login(rows.last(), "new")) }
        session.resumed(prior, login(rows.first(), "new"))
        session.start(review)
        assertEquals(EnrollmentProfileOutcome.RequiresPin, session.state.value.results.getValue("two").profiles)
        session.retry(rows.last(), "1234", review = review)
        assertEquals(EnrollmentStep.Backup, session.state.value.step)
        assertEquals(1, f.log.count { it == "enroll two" })
        assertEquals(1, f.log.count { it == "activate" })
    }

    @Test fun cancellationAfterMembershipCommitRetriesActivationWithoutSpendingAnotherChallenge() = runTest {
        val f = Fixture()
        f.enroll = { login, _, _, _ ->
            f.list.lastCommitted = EnrollmentMember(SyncAccount("verified", login.user, "Studio", login.name), login, "join", f.list)
            throw CancellationException()
        }
        val session = f.coordinator()
        session.select(rows.last(), false)
        assertFailsWith<CancellationException> { session.start(review) }
        assertEquals(MembershipOutcome.Enrolled, session.state.value.results.getValue("one").membership)
        assertEquals(EnrollmentFailure.Retry, session.state.value.activationFailure)
        session.retryActivation()
        assertEquals(listOf("enroll one", "activate", "profiles one"), f.log)
        assertEquals(EnrollmentStep.Backup, session.state.value.step)
    }

    @Test fun interruptionDuringDeliveryPreservesRetryAndBackup() = runTest {
        val f = Fixture()
        f.profiles = { _, _, _, _ -> throw CancellationException() }
        val session = f.coordinator()
        assertFailsWith<CancellationException> { session.start(review) }
        assertEquals(EnrollmentStep.Resolving, session.state.value.step)
        assertTrue(session.state.value.results.values.all { it.profiles == EnrollmentProfileOutcome.Unavailable })
        session.finishResolution()
        assertEquals(EnrollmentStep.Backup, session.state.value.step)
    }

    @Test fun replacementConfirmationIsBoundToTheReviewedKeyLoginAndJoin() = runTest {
        val f = Fixture()
        val first = login(rows.first())
        val conflict = EnrollmentConflict(first, "verified/alice", "join", "old")
        assertFalse(conflict.matches(first, "verified/alice", "new", "old"))
        assertFalse(conflict.matches(first, "verified/alice", "join", "other"))
        assertFalse(conflict.matches(login(rows.first(), "changed"), "verified/alice", "join", "old"))
        f.enroll = { target, _, _, accepted -> if (target.account == "one" && accepted !== conflict) throw conflict }
        val session = f.coordinator()
        session.start(review)
        session.retry(rows.first(), review = review)
        assertEquals(1, f.log.count { it == "enroll one" })
        session.retry(rows.first(), replace = true, review = review)
        assertEquals(EnrollmentStep.Backup, session.state.value.step)
    }

    @Test fun restoredLoginDoesNotPromoteAReportedEndpoint() {
        val route = emptyBody.set("url", server.url).set("source", "reported")
        val entry = emptyBody.with("addresses" to JsonArray(listOf(route)))
        val local = emptyBody.with("accounts" to emptyBody.with("verified/alice" to emptyBody.set("login", "restored")))
        assertFalse(local.reachedForEnrollment(entry, server.url, "restored", link = false))
        assertTrue(local.reachedForEnrollment(entry, server.url, "new", link = false))
        assertTrue(local.reachedForEnrollment(entry, server.url, null, link = true))
    }
}
