package org.siloserver.silo.common.player.video

import kotlin.test.Test
import kotlin.test.assertFalse

class PlaybackContainerPolicyTest {
    @Test
    fun media3ContainersExcludeBdavTransportStreams() {
        // Media3's TsExtractor reads 188-byte packets only; Blu-ray/AVCHD
        // m2ts/mts use 192-byte packets and must be remuxed by the server.
        listOf("m2ts", "mts").forEach { container ->
            assertFalse(container in media3OriginalPlaybackContainers, "container=$container")
        }
    }
}
