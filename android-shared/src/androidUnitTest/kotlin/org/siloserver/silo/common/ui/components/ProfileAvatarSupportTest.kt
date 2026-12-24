package org.siloserver.silo.common.ui.components

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProfileAvatarSupportTest {
    private val uploadRef =
        "upload:profile-avatars/1/8bf465bc-3a0b-4cca-87b9-4a1473890be6/original.webp"
    private val uploadObject =
        "https://r2.example.test/silos3private/silo/dev/profile-avatars/1/" +
            "8bf465bc-3a0b-4cca-87b9-4a1473890be6/w256.webp"

    private fun signedUploadUrl(signature: String) =
        "$uploadObject?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Expires=900&X-Amz-Signature=$signature"

    @Test
    fun resigningTheSameUploadKeepsOneStableCacheKey() {
        // The presigned URL is re-signed on every GET /profiles (15-minute
        // expiry), so keying the caches by the URL would re-download the same
        // bytes forever.
        val first = resolveProfileAvatar("", ProfileAvatarRef(uploadRef, signedUploadUrl("sigA")))
        val second = resolveProfileAvatar("", ProfileAvatarRef(uploadRef, signedUploadUrl("sigB")))

        assertEquals(uploadObject, first?.cacheKey)
        assertEquals(first?.cacheKey, second?.cacheKey)
        // ...while the URLs themselves genuinely differ.
        assertTrue(first?.url != second?.url)
    }

    @Test
    fun presetUsesItsSignedLinkAndCachesByRevision() {
        fun resolve(revision: String, signature: String, id: String = "cow") = resolveProfileAvatar(
            "https://other.example",
            ProfileAvatarRef("preset:farm-cow", "https://silo.example/api/v2/profile-avatars/farm-$id.$revision.png?exp=1&sig=$signature"),
        )
        // The profile's own server, not the active one, signed the link.
        assertEquals("https://silo.example/api/v2/profile-avatars/farm-cow.0a.png?exp=1&sig=x", resolve("0a", "x")?.url)
        assertEquals(resolve("0a", "x")?.cacheKey, resolve("0a", "y")?.cacheKey)
        assertTrue(resolve("0a", "x")?.cacheKey != resolve("0b", "x")?.cacheKey)
        assertEquals("https://other.example/profile-avatars/farm-cow.png", resolve("0a", "x", id = "hen")?.url)
        // The picker's catalog links are server-relative.
        val relative = "/api/v2/profile-avatars/farm-cow.0a.png?exp=1&sig=x"
        assertEquals("https://silo.example/base$relative", resolveProfileAvatar("https://silo.example/base/", ProfileAvatarRef("preset:farm-cow", relative))?.url)
    }
}
