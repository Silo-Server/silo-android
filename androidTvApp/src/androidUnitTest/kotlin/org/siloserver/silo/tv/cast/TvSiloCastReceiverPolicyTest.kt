package org.siloserver.silo.tv.cast

import org.siloserver.silo.cast.SiloCastCommandReceipt
import org.siloserver.silo.tv.cast.TvSiloCastReceiverPolicy.Admission
import org.siloserver.silo.tv.cast.TvSiloCastReceiverPolicy.CommandLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which of several controllers may play on the TV; as in silo-apple's SiloControlMultiControllerTests. */
class TvSiloCastReceiverPolicyTest {
    private val policy = TvSiloCastReceiverPolicy

    @Test
    fun aLaunchNeedsReadinessForTheActiveGeneration() {
        assertTrue(policy.canLaunchBorrowed("g1", "g1"))
        assertFalse(policy.canLaunchBorrowed("g1", "g2"))
        assertFalse(policy.canLaunchBorrowed(null, "g1"))
        assertFalse(policy.canLaunchBorrowed("g1", null))
    }

    @Test
    fun reuseNeedsTheSameConnectionOrTheIssuedToken() {
        fun reuse(matches: Boolean = true, identityConnection: String? = "conn-1", issued: String? = "tok", offered: String? = null) =
            policy.mayReuseIdentity(matches, identityConnection, "conn-2", issued, offered)
        assertTrue(policy.mayReuseIdentity(true, "conn-1", "conn-1", null, null))
        assertFalse("a copied device ID alone proves nothing", reuse())
        assertTrue(reuse(offered = "tok"))
        assertFalse(reuse(offered = "tok-guess"))
        assertFalse(reuse(issued = null, offered = "tok"))
        assertFalse(reuse(matches = false, offered = "tok"))
    }

    @Test
    fun reauthorizationKeepsTheOwnerAndQuietlyDropsAnEndedLender() {
        // Same-server controller: still authorized whatever the identity does.
        assertEquals(
            TvSiloCastReceiverPolicy.Reauthorization(isAuthorized = true, clearsReadiness = false, notifyServerMismatch = false),
            policy.reauthorize(wasAuthorized = true, matchesEffectiveServer = true, readyGeneration = null, activeGeneration = "g1"),
        )
        // Cross-server controller whose own identity is still active.
        assertTrue(policy.reauthorize(true, false, "g1", "g1").isAuthorized)
        // Its identity ended (title over, idle end): unauthorized, readiness cleared, no misleading error.
        val ended = policy.reauthorize(true, false, "g1", null)
        assertFalse(ended.isAuthorized)
        assertTrue(ended.clearsReadiness)
        assertFalse(ended.notifyServerMismatch)
        // Another controller's cross-server identity took over under a same-server one.
        val displaced = policy.reauthorize(true, false, null, "g2")
        assertFalse(displaced.isAuthorized)
        assertTrue(displaced.notifyServerMismatch)
    }

    /** A thousand commands a second for ten seconds. Returns how many got an answer. */
    private fun CommandLog.flood(id: (Int) -> String?): Int = (0 until 10_000).count { i ->
        when (admit(id(i), 1_000_000L + i)) {
            CommandLog.Admission.Perform -> {
                id(i)?.let { remember(SiloCastCommandReceipt(it, accepted = true)) }
                true
            }
            CommandLog.Admission.Ignored -> false
            else -> true
        }
    }

    // What the budget lets through in that time, and one notice a second.
    private val mostAnswers = 40 + 10 * 20 + 11

    @Test
    fun aFloodOfNewCommandsGetsFewAnswers() {
        val log = CommandLog()
        val answers = log.flood { "command-$it" }
        assertTrue("$answers answers", answers <= mostAnswers)
        assertTrue("${log.remembered.size} stored", log.remembered.size <= 128)
    }

    @Test
    fun aFloodOfOneCommandGetsFewAnswersToo() {
        val log = CommandLog()
        val answers = log.flood { "command" }
        assertTrue("$answers answers", answers <= mostAnswers)
        assertEquals(1, log.remembered.size)
    }

    @Test
    fun anIdThatIsTooLongIsNeitherRunNorStored() {
        val log = CommandLog()
        val answers = log.flood { "x".repeat(100_000) + it }
        assertTrue("$answers answers", answers <= mostAnswers)
        assertEquals(0, log.remembered.size)
        assertEquals(CommandLog.Admission.UnusableId, CommandLog().admit("x".repeat(65), 0))
        assertEquals(CommandLog.Admission.Perform, CommandLog().admit("x".repeat(64), 0))
    }

    @Test
    fun aRepeatedCommandHearsItsFirstAnswer() {
        val log = CommandLog()
        val first = SiloCastCommandReceipt("a", accepted = false, code = "command_failed")
        assertEquals(CommandLog.Admission.Perform, log.admit("a", 0))
        log.remember(first)
        assertEquals(CommandLog.Admission.Replay(first), log.admit("a", 500))
        // Also when the phone has just used up its budget.
        repeat(40) { assertEquals(CommandLog.Admission.Perform, log.admit(null, 10_000)) }
        assertEquals(CommandLog.Admission.Replay(first), log.admit("a", 10_000))
        assertEquals(CommandLog.Admission.Ignored, log.admit("a", 10_010))
    }

    @Test
    fun aCommandOverTheBudgetCanBeSentAgainLater() {
        val log = CommandLog()
        repeat(40) { log.admit(null, 0) }
        assertEquals(CommandLog.Admission.RateLimited, log.admit("a", 0))
        assertEquals(CommandLog.Admission.Ignored, log.admit("b", 10))
        assertEquals(CommandLog.Admission.Perform, log.admit("a", 100))
    }
}
