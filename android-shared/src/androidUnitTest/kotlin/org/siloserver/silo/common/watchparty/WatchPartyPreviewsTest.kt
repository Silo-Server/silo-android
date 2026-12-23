package org.siloserver.silo.common.watchparty

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.viewmodel.WatchPartyItem

class WatchPartyPreviewsTest {
    @Test
    fun `another identity never sees the titles the last one picked`() = runTest {
        listOf(
            IdentityTransitionKind.PROFILE_SWITCH,
            IdentityTransitionKind.ACCOUNT_REPLACE,
            IdentityTransitionKind.SERVER_SWITCH,
        ).forEach { kind ->
            val identity = DefaultIdentityTransitionBarrier()
            val previews = WatchPartyPreviews(identity)
            val item = WatchPartyItem(contentId = "movie:1", contentType = "movie", title = "First")
            previews.put(item)
            assertEquals(item, previews.get("movie:1"))

            identity.changing(kind) {
                assertNull(previews.get("movie:1"), "$kind")
            }

            assertNull(previews.get("movie:1"), "$kind")
            previews.put(item)
            assertEquals(item, previews.get("movie:1"))
        }
    }
}
