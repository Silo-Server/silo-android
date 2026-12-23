package org.siloserver.silo.common.network

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.network.AndroidServerRegistry
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class AndroidServerIdentityTest {

    @Test
    fun matchesSchemeAndHostCaseAndDefaultPorts() {
        val phone = wireId("https://Media.Example.test/library")
        val tv = wireId("HTTPS://media.example.test:443/library/")

        assertFalse(phone == tv, "persisted registry keys remain unchanged")
        assertTrue(AndroidServerRegistry.serverIdsMatch(phone, tv))
        assertTrue(
            AndroidServerRegistry.serverIdsMatch(
                wireId("http://MEDIA.example.test:80/library"),
                wireId("http://media.example.test/library"),
            ),
        )
        // The port and the path's case tell servers apart.
        assertFalse(AndroidServerRegistry.serverIdsMatch(phone, wireId("https://media.example.test:8443/library")))
        assertFalse(AndroidServerRegistry.serverIdsMatch(phone, wireId("https://media.example.test/Library")))
        assertFalse(AndroidServerRegistry.serverIdsMatch(null, phone))
    }

    private fun wireId(url: String): String =
        AndroidServerRegistry.idFor(url.trim().trimEnd('/'))
}
