package org.siloserver.silo.common.sync

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray

/** Approval material is owned by its deadline; expiry drops the optional proof instead of failing sign-in. */
class SyncPasskeyDeadlineTest {
    private val window = TimeUnit.MINUTES.toNanos(PASSKEY_APPROVAL_WINDOW_MINUTES)

    @Test
    fun expiredApprovalSessionYieldsNoProofButMembershipChangesStillFail() {
        var now = 1_000L
        val session = PasskeyApprovalSession(random(16), "credential", random(), emptyMap(), { now }, now + window,
            scheduleTimer = false)
        // Active: a membership the session never verified is still refused, not silently dropped.
        assertFailsWith<IllegalStateException> {
            session.approveIfActive(emptyBody, "sign-in", "server", "account", "kid", "device", "challenge", "reply")
        }
        now += window
        assertNull(session.approveIfActive(emptyBody, "sign-in", "server", "account", "kid", "device", "challenge", "reply"))
        // The signing path itself keeps its expiry check.
        assertFailsWith<PasskeyApprovalExpired> {
            session.approve(emptyBody, "sign-in", "server", "account", "kid", "device", "challenge", "reply")
        }
        assertFalse(session.isActive())
    }

    @Test
    fun deadlineSecretIsReadableOnlyInsideTheWindow() {
        var now = 0L
        val secret = DeadlineSecret(ByteArray(32) { 7 }, deadlineNanos = 100L, clock = { now }, scheduleTimer = false)
        assertContentEquals(ByteArray(32) { 7 }, secret.withSecret { it.copyOf() })
        now = 100L
        assertFailsWith<PasskeyApprovalExpired> { secret.withSecret { it.copyOf() } }
        assertNull(secret.withSecretOrNull { it.copyOf() })
        assertFalse(secret.isLive)
    }

    @Test
    fun aWipeWaitsUntilTheScopedUseEnds() {
        val secret = DeadlineSecret(ByteArray(32) { 9 }, Long.MAX_VALUE, clock = { 0L }, scheduleTimer = false)
        var seenAfterWipeAttempt: ByteArray? = null
        lateinit var wiper: Thread
        secret.withSecret { bytes ->
            // The timer's wipe is close(); started during the use, it must wait for the lock.
            wiper = Thread { secret.close() }.also { it.start() }
            wiper.join(200)
            assertTrue(wiper.isAlive)
            seenAfterWipeAttempt = bytes.copyOf()
        }
        wiper.join()
        assertContentEquals(ByteArray(32) { 9 }, seenAfterWipeAttempt)
        assertFailsWith<PasskeyApprovalExpired> { secret.withSecret { } }
    }

    @Test
    fun passkeyResultOwnsItsPrfAndStillCompletesAfterExpiry() {
        var now = 0L
        val original = ByteArray(32) { 3 }
        val result = PasskeyResult("credential", original, emptyBody, now + window, { now }, scheduleTimer = false)
        // The result keeps a private copy; the caller's array is the caller's to wipe.
        assertContentEquals(ByteArray(32) { 3 }, original)
        original.fill(0)
        assertContentEquals(ByteArray(32) { 3 }, result.withSecret { it.copyOf() })
        val live = result.session(random(16), emptyMap())
        assertTrue(live.isActive())
        live.close()

        now += window
        assertFailsWith<PasskeyApprovalExpired> { result.withSecret { it.copyOf() } }
        // An operation that already landed (an opener write, a record open) still returns a session; it starts closed.
        val expired = result.session(random(16), emptyMap())
        assertFalse(expired.isActive())
        assertFalse(expired.canApprove(emptyBody, "server", "account", "kid"))
        result.clear()
    }

    @Test
    fun queuedRemovalIsAppliedOnlyForTheSameJoin() {
        val doc = emptyBody.set("version", 4L)
            .with("devices" to JsonArray(listOf(
                emptyBody.set("id", "old").set("kind", "tv").set("added_at", "2026-01-01T00:00:00.000Z"),
                emptyBody.set("id", "rejoined").set("kind", "tv").set("added_at", "2026-02-01T00:00:00.000Z"),
            )))
            .with("openers" to JsonArray(emptyList()), "servers" to JsonArray(emptyList()),
                "removed" to emptyBody.with("devices" to JsonArray(emptyList()), "openers" to JsonArray(emptyList())))
        val at = "2026-03-01T00:00:00.000Z"
        val (changed, applied) = doc.applyQueuedRemovals(listOf(
            emptyBody.set("id", "old").set("join", "2026-01-01T00:00:00.000Z").set("at", at),
            emptyBody.set("id", "rejoined").set("join", "2025-12-01T00:00:00.000Z").set("at", at),
        ), own = "phone")
        assertTrue(applied)
        assertEquals(listOf("rejoined"), changed.objects("devices").map { it.str("id") })
        assertTrue(changed.value("removed").member("devices", "old") != null)
        val (unchanged, none) = doc.applyQueuedRemovals(listOf(
            emptyBody.set("id", "rejoined").set("join", "2025-12-01T00:00:00.000Z").set("at", at),
        ), own = "phone")
        assertFalse(none)
        assertEquals(doc, unchanged)
        assertFailsWith<IllegalArgumentException> {
            doc.applyQueuedRemovals(listOf(emptyBody.set("id", "phone").set("join", "").set("at", at)), own = "phone")
        }
    }

    @Test
    fun aListBetweenTheTwoLimitsSealsOnlyWithTheRevocationLimit() {
        // 917,504 < canonical size <= 1,048,576: the size a repaired removal can reach.
        val doc = emptyBody.set("version", 1L).set("padding", "a".repeat(960_000))
        val key = random()
        val record = random(16)
        assertFailsWith<SyncListFull> { SyncRecord.seal(doc, key, record, 1, revoking = false) }
        SyncRecord.seal(doc, key, record, 1, revoking = true)
    }
}
