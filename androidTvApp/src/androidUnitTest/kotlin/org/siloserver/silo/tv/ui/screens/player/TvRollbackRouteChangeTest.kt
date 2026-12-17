package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals

/** A subtitle rollback never takes a route change and drops it. */
class TvRollbackRouteChangeTest {
    @Test
    fun `only a restoring rollback with its snapshot mounts the change itself`() {
        assertEquals(true, rollbackMountsRouteChange(restoreUi = true, hasSnapshot = true, inPlace = false, damagedVideo = false))
        // Adoption Superseded or Failed: no UI restore.
        assertEquals(false, rollbackMountsRouteChange(restoreUi = false, hasSnapshot = true, inPlace = false, damagedVideo = false))
        // A superseded adoption left no snapshot.
        assertEquals(false, rollbackMountsRouteChange(restoreUi = true, hasSnapshot = false, inPlace = false, damagedVideo = false))
        // A damaged video never remounts the predecessor.
        assertEquals(false, rollbackMountsRouteChange(restoreUi = true, hasSnapshot = true, inPlace = false, damagedVideo = true))
        // In place: the MediaItem never changed, so the change is applied apart.
        assertEquals(false, rollbackMountsRouteChange(restoreUi = true, hasSnapshot = true, inPlace = true, damagedVideo = false))
    }
}
