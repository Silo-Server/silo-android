package org.siloserver.silo.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.repository.port.PersonalWrite
import org.siloserver.silo.repository.port.PersonalWriteHandle
import org.siloserver.silo.repository.port.UserItemStatePort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TitleRatingsTest {
    private class Identity : TokenManager by TokenManagerImpl() {
        var scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", "proof", identityGeneration = 0)
        override suspend fun snapshotCurrentScope() = scope
    }

    private class Port(val identity: Identity) : UserItemStatePort by NoOpUserItemStatePort {
        private var next = 0L
        override suspend fun beginPersonalWrite(command: PersonalWrite) =
            PersonalWriteHandle(++next, identity.scope, command)
    }

    private class Request(val sent: String, val reply: CompletableDeferred<HttpStatusCode> = CompletableDeferred())

    /** The real store, repository and API over a server that answers when the test says so. */
    private class Fixture {
        val identity = Identity()
        val barrier = DefaultIdentityTransitionBarrier()
        val requests = Channel<Request>(Channel.UNLIMITED)
        val client = HttpClient(
            MockEngine { request ->
                val sent = Request("${request.method.value} ${request.body.toByteArray().decodeToString()}".trim())
                requests.send(sent)
                respond("", sent.reply.await())
            },
        )
        val ratings = TitleRatings(
            PersonalDataRepository(PersonalDataApi(client, tokenManager = identity), Port(identity), identityTransitions = barrier),
            CatalogRepository(CatalogApi(client), identityTransitions = barrier),
        )

        suspend fun request() = withContext(Dispatchers.Default) { withTimeout(5_000) { requests.receive() } }

        fun rate(score: Int?) = ratings.rate(ITEM, score, ratings.owner())
        suspend fun shown() = ratings.rating(ITEM).first()
    }

    private fun ratingTest(block: suspend Fixture.() -> Unit) = runTest {
        val fixture = Fixture()
        try {
            fixture.block()
        } finally {
            fixture.client.close()
        }
    }

    @Test
    fun onlyTheNewestChoiceMadeDuringAWriteIsSent() = ratingTest {
        rate(4)
        val first = request()
        rate(6)
        rate(10)
        first.reply.complete(HttpStatusCode.NoContent)
        val second = request()
        assertEquals("""PUT {"rating":10}""", second.sent)
        second.reply.complete(HttpStatusCode.NoContent)
        // A later choice still goes out, so the queue ended cleanly.
        rate(2)
        assertEquals("""PUT {"rating":2}""", request().sent)
    }

    @Test
    fun aRatingNeverCrossesToAnotherProfile() = ratingTest {
        val oldRead = ratings.beginRead()
        // Stars still open: switching profile closes the page, and closing the page saves them.
        val opener = ratings.owner()
        rate(8)
        val write = request()
        rate(10)
        barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) {
            identity.scope = identity.scope.copy(profileId = "other", identityGeneration = barrier.generation.value)
        }
        assertNull(shown().score)
        write.reply.complete(HttpStatusCode.ServiceUnavailable)
        ratings.read(ITEM, oldRead, 8)
        ratings.rate(ITEM, 10, opener)
        assertEquals(TitleRatings.Rating(), shown())
        // The next request is the new profile's own, not the old one's queued or open choice.
        rate(3)
        assertEquals("""PUT {"rating":3}""", request().sent)
        assertTrue(requests.isEmpty)
    }

    private companion object {
        const val ITEM = "movie-1"
    }
}
