package org.siloserver.silo.model.catalog

import kotlin.test.Test
import kotlin.test.assertEquals

class EpisodeTranslationMergeTest {
    @Test fun translationResponsePreservesWatchedProgressAndFiles() {
        val current = EpisodeListItem("episode", 1, 1, overview = "Original",
            userData = LeafItemUserData(played = true, positionSeconds = 42.0),
            files = listOf(EpisodeFile(17)))
        val stale = current.copy(overview = "Localized", userData = LeafItemUserData(played = false),
            files = emptyList(), machineTranslatedFields = listOf("overview"))
        val merged = current.withTranslatedDescription(stale)
        assertEquals(current.userData, merged.userData)
        assertEquals(current.files, merged.files)
        assertEquals("Localized", merged.overview)
        assertEquals(listOf("overview"), merged.machineTranslatedFields)
    }
}
