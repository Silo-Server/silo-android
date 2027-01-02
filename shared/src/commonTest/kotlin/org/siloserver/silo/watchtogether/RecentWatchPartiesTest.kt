package org.siloserver.silo.watchtogether

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class RecentWatchPartiesTest {
    private val storage = object : RecentWatchPartyStorage {
        private var value: String? = null
        override fun read() = value
        override fun write(value: String?) { this.value = value }
    }

    @Test
    fun signOutForgetsThePartyWhileItIsBeingRead() = runTest {
        val login = Mutex()
        var signedIn: RecentPartyOwner? = RecentPartyOwner("server", "login", "profile")
        val parties = RecentWatchParties(
            storage,
            owner = { login.withLock { signedIn } },
            nowEpochMs = { 1_000L },
        )
        parties.remember("room", "CODE", wasHost = false)

        // Sign-out holds the login's lock, which reading the owner needs, while it forgets the party.
        withTimeout(5.seconds) {
            val reading = login.withLock {
                async { parties.current() }.also {
                    yield()
                    parties.forget()
                    signedIn = null
                }
            }
            assertNull(reading.await())
        }
    }
}
