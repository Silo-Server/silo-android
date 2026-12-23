package org.siloserver.silo.tv.cast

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
}
