package org.siloserver.silo.model.download

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfflineArtworkTest {

    @Test
    fun onlySameServerArtworkProxyPathsForTheKindAreFetched() {
        assertTrue(isOfflineArtworkFetchUrl("/api/v2/downloads/dl_1/artwork/poster", OFFLINE_ARTWORK_POSTER))
        assertTrue(isOfflineArtworkFetchUrl(" /api/v2/downloads/dl_1/artwork/series_poster ", OFFLINE_ARTWORK_SERIES_POSTER))

        assertFalse(isOfflineArtworkFetchUrl("https://evil.example/api/v2/downloads/dl_1/artwork/poster", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("//evil.example/api/v2/downloads/dl_1/artwork/poster", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("/api/v2/downloads/dl_1/artwork/backdrop", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("/api/v2/downloads/dl_1/artwork/poster", OFFLINE_ARTWORK_SERIES_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("/api/v2/downloads/dl_1/subtitles/poster", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("/api/v2/downloads/../users/artwork/poster", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("/api/v2/downloads/a/b/artwork/poster", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("/api/v2/downloads//artwork/poster", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("/api/v2/downloads/dl_1/artwork/poster?x=1", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("/api/v2/downloads/dl_1\\artwork\\poster", OFFLINE_ARTWORK_POSTER))
        assertFalse(isOfflineArtworkFetchUrl("", OFFLINE_ARTWORK_POSTER))
    }
}
