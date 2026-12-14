package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.server.CachedProfile
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.PairedProfileChoice

@RunWith(RobolectricTestRunner::class)
class TvSharedProfilesTest {
    private val shared = "adca47bd-2032-4b48-9bfd-14ef9a19c752"
    private fun member(id: String, person: String = "one", online: Boolean = true, sync: String? = shared) =
        TvProfileList(person, "server-$id", id, "login-$id", "Server $id", "Sam",
            listOf(Profile("profile-$id", "Sam", hasPin = true, isChild = true, syncId = sync,
                libraryRestrictionsEnabled = true, allowedLibraryIds = if (id == "a") emptyList() else listOf(3))),
            online)

    @Test
    fun oneFaceVerifiesOncePerLoginAndPreservesEachServersLocalIdentityAndLimits() = runTest {
        val face = tvProfileFaces("a", listOf(member("a"), member("b"), member("c"),
            member("d", person = "two"), member("e", sync = null))).single()
        assertEquals(3, face.members.size)
        assertEquals(emptyList(), face.members.first().profile.allowedLibraryIds)
        assertEquals(listOf(3), face.members.last().profile.allowedLibraryIds)
        val calls = mutableListOf<String>()
        val choices = tvProfileChoices(face, "0123") { member, pin ->
            assertEquals("0123", pin)
            calls += member.account.accountId
            "proof-${member.profile.id}"
        }
        assertEquals(listOf("a", "b", "c"), calls.sorted())
        assertEquals(3, choices.size)
        for (choice in choices) {
            assertEquals("login-${choice.accountId}", choice.loginId)
            assertEquals("profile-${choice.accountId}", choice.profileId)
            assertEquals("proof-${choice.profileId}", choice.token)
        }
    }

    @Test
    fun aMissingMappingAnOfflineServerAndARejectedPinCannotGrantAccess() = runTest {
        val face = tvProfileFaces("a", listOf(member("a"), member("b", online = false), member("c"),
            member("d", sync = null))).single()
        var attempts = 0
        val choices = tvProfileChoices(face, "1111") { member, _ ->
            attempts++
            if (member.account.accountId == "a") "a-proof" else null
        }
        assertEquals(2, attempts)
        assertEquals("a", choices.single().accountId)
        assertTrue(tvProfileChoices(face, null) { _, _ -> error("PIN required") }.isEmpty())
        assertTrue(tvProfileFaces("d", listOf(member("a"), member("d", sync = null))).isEmpty())
    }

    @Test
    fun accountActivationAndDeletionAreFencedToTheOriginalSavedLogin() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("tv-shared-profiles", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val choices = listOf("a", "b", "c").map { label ->
            val server = registry.addOrUpdate("https://$label.test")
            val account = tokens.replaceAccountSession(serverId = server,
                accessToken = "access-$label", refreshToken = "refresh-$label", expiresIn = 3600,
                account = AccountSignIn("user-$label", "Sam"))
            registry.setCachedProfiles(account, listOf(CachedProfile(label, "Sam", hasPin = true, syncId = shared)))
            PairedProfileChoice(server, account, requireNotNull(tokens.savedLoginId(server, account)),
                shared, label, "proof-$label")
        }
        val target = choices.first()
        val before = requireNotNull(tokens.snapshotCurrentScope())
        assertTrue(tokens.commitPairedProfiles(before, choices, target.accountId) { true })
        val active = requireNotNull(tokens.snapshotCurrentScope())
        val refreshed = listOf(CachedProfile("a", "Alex", hasPin = true, syncId = shared))
        fun cached() = registry.accounts.value.single { it.localAccountId == target.accountId }.cachedProfiles
        assertTrue(tokens.cachePairedProfiles(active, target.serverId, target.accountId, target.loginId, refreshed))
        assertEquals(refreshed, cached())
        assertFalse(tokens.cachePairedProfiles(before, target.serverId, target.accountId, target.loginId, emptyList()))
        assertFalse(tokens.cachePairedProfiles(active, target.serverId, target.accountId, "wrong-login", emptyList()))
        assertEquals(refreshed, cached())
        assertEquals("access-a", tokens.getAccessToken())
        assertEquals("proof-a", tokens.getProfileToken())
        assertEquals(setOf("a", "b", "c"), registry.accounts.value.map { it.profileId }.toSet())
        val b = choices[1]
        registry.switchToAccount(b.serverId, b.accountId)
        assertEquals("proof-b", tokens.getProfileIdentity().profileToken)
        assertFalse(tokens.commitPairedProfiles(before, choices, target.accountId) { true })
        val clear = PairedProfileChoice(b.serverId, b.accountId, b.loginId, "", null, null, "b")
        assertTrue(tokens.commitPairedProfiles(requireNotNull(tokens.snapshotCurrentScope()), listOf(clear), null) { true })
        assertNull(tokens.getProfileId())
        assertNull(tokens.getProfileToken())
        assertEquals("a", registry.accounts.value.single { it.localAccountId == target.accountId }.profileId)
        tokens.replaceAccountSession(serverId = b.serverId, accessToken = "replacement", refreshToken = "r",
            expiresIn = 3600, account = AccountSignIn("user-b", "Sam"))
        assertFalse(tokens.commitPairedProfiles(requireNotNull(tokens.snapshotCurrentScope()), choices, target.accountId) { true })
        assertEquals("replacement", tokens.getAccessToken())
        assertNull(tokens.getProfileToken())
    }
}
