package org.siloserver.silo.android.ui.screens.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.siloserver.silo.common.sync.PageAction
import org.siloserver.silo.common.sync.PagePrompt
import org.siloserver.silo.common.sync.PageTarget

class SyncPanelReviewTest {
    @Test
    fun approvedMutationBlocksDismissalImmediatelyUntilDelivery() = runBlocking {
        val review = SyncPageReview()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            review.confirm(PagePrompt.Change(PageAction.Delete))
        }
        val prompt = checkNotNull(review.change)
        prompt.answer(true)
        prompt.answer(false)
        assertTrue(review.committing)
        assertTrue(result.await())
        assertTrue(review.committing)
        review.changeDelivered()
        assertFalse(review.committing)
    }

    @Test
    fun sharingAndDecliningRemainDismissible() = runBlocking {
        val review = SyncPageReview()
        for (action in listOf(PageAction.Share, PageAction.Delete)) {
            val response = async(start = CoroutineStart.UNDISPATCHED) {
                review.confirm(PagePrompt.Change(action))
            }
            val approve = action == PageAction.Share
            checkNotNull(review.change).answer(approve)
            assertEquals(approve, response.await())
            assertFalse(review.committing)
        }
    }

    @Test
    fun playerAccessBlocksDismissalOnlyForApprovedTargets() = runBlocking {
        val review = SyncPageReview()
        val targets = listOf(PageTarget("id", "Home", emptyList()))
        for (selected in listOf(emptyList(), targets)) {
            val response = async(start = CoroutineStart.UNDISPATCHED) {
                review.choose(PagePrompt.Access("Player", targets, 1, false, "player://result"))
            }
            checkNotNull(review.access).answer(selected)
            assertEquals(selected.isNotEmpty(), review.committing)
            assertEquals(selected, response.await())
        }
    }

    @Test
    fun duplicateDestinationMarksBothProfilesUntilResolved() {
        val matches = mapOf("a" to "1", "b" to "2", "c" to "2")
        assertEquals(setOf("b", "c"), conflictingProfileMatches(matches))
        assertTrue(conflictingProfileMatches(matches - "b").isEmpty())
        assertTrue(conflictingProfileMatches(matches + ("c" to "3")).isEmpty())
    }
}
