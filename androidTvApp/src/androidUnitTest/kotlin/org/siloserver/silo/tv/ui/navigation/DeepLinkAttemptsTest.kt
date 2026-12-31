package org.siloserver.silo.tv.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals

class DeepLinkAttemptsTest {
    @Test
    fun aLinkThatNeverArrivesIsGivenUpAndTheSameLinkWorksWhenSentAgain() {
        val attempts = DeepLinkAttempts()
        val tries = { attempts.onQueueChanged("silo://play/movie-1"); attempts.next() }

        assertEquals(listOf(1, 2, 3, null), List(4) { tries() })

        attempts.onQueueChanged(null)
        assertEquals(1, tries())
    }
}
