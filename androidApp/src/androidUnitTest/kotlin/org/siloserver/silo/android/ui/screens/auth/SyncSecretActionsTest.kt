package org.siloserver.silo.android.ui.screens.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.siloserver.silo.common.R
import org.siloserver.silo.common.sync.SyncPasskeyServiceMismatch
import org.siloserver.silo.common.sync.SyncProblem

class SyncSecretActionsTest {
    @Test
    fun cancellingAReceiverPreventsOverlappingRestoresAndAllowsRetry() = runBlocking {
        val actions = SyncSecretActions(this)
        var attempts = 0
        actions.work {
            attempts++
            awaitCancellation()
        }
        actions.work { attempts++ }
        yield()
        assertEquals(1, attempts)
        assertTrue(actions.busy)
        actions.cancel()
        yield()
        assertFalse(actions.busy)
        assertNull(actions.failure)

        actions.work { throw SyncPasskeyServiceMismatch() }
        yield()
        assertFalse(actions.busy)
        assertEquals(R.string.sync_customPageHelp, actions.failure)

        actions.work { throw SyncProblem(429, "rate_limited", 30) }
        yield()
        assertFalse(actions.busy)
        assertEquals(R.string.error_rate_limited, actions.failure)
        actions.work { attempts++ }
        yield()
        assertEquals(2, attempts)
        assertNull(actions.failure)
    }

    @Test
    fun cancelledUnlockCannotRunThePendingOpener() = runBlocking {
        val actions = SyncSecretActions(this)
        var opened = false
        actions.afterUnlock = { opened = true }
        actions.work { opened = true }
        actions.cancel()
        yield()
        assertFalse(opened)
        assertNull(actions.afterUnlock)
        assertFalse(actions.busy)
    }
}
