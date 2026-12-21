package org.siloserver.silo.android.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlFeedbackTest {
    @Test fun oldRevisionsCannotUndoAChoiceAndATransportReplacementStartsFresh() {
        val updates = RemoteControlFeedback()
        assertTrue(updates.accept(5L))
        assertFalse(updates.accept(4L))
        assertFalse(updates.accept(5L))
        assertTrue(updates.beginAction("skip", 10L))
        assertFalse(updates.beginAction("skip", 100L))
        updates.reset()
        assertTrue(updates.accept(1L))
        assertTrue(updates.beginAction("skip", 200L))
    }

    @Test fun delayedSubtitleEchoDoesNotSwallowTheNextPress() {
        val updates = RemoteControlFeedback()
        updates.requestDelay(50, 1L)
        updates.requestDelay(100, 10L)
        assertEquals(100, updates.delay(50, 100L))
        assertEquals(100, updates.delay(100, 200L))
        assertEquals(-50, updates.delay(-50, 250L))
        updates.requestDelay(50, 300L)
        assertEquals(-100, updates.delay(-100, 2_400L))
    }

    @Test fun aReportBeforeBothWritesCannotAcknowledgeTheReset() {
        val updates = RemoteControlFeedback()
        updates.requestDelay(50, 1L)
        updates.requestDelay(0, 10L)
        assertEquals(0, updates.delay(0, 20L))
        assertEquals(0, updates.delay(50, 30L))
        assertEquals(0, updates.delay(0, 40L))
        assertEquals(-50, updates.delay(-50, 50L))
    }
}
