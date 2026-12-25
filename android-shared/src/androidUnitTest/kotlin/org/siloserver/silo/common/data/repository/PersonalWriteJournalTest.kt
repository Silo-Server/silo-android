package org.siloserver.silo.common.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.network.*
import org.siloserver.silo.repository.port.*
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
class PersonalWriteJournalTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SiloDatabase::class.java)
        .allowMainThreadQueries().build()
    private var scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", "proof", identityGeneration = 1)
    private var login: String? = "login-1"
    private val authority = object : DurableLoginAuthorityProvider {
        override suspend fun snapshotDurableLoginAuthority() = login?.let { DurableLoginAuthority(it, scope) }
    }
    private fun repo() = RoomUserItemStateRepository(db, { scope }, ebookAuthorities = authority)
    @AfterTest fun close() = db.close()

    @Test fun newWritesPersistExactWireAndAuthorityWithoutCredentialsAndSettleIndividually() = runTest {
        val repo = repo()
        for (command in listOf(PersonalWrite.Watched("item", true), PersonalWrite.Rating("item", 4), PersonalWrite.Rating("item", null))) {
            val handle = assertNotNull(repo.beginPersonalWrite(command))
            val row = assertNotNull(db.dirtyOperationDao().getById(handle.opId))
            assertEquals("personal_uncertain", row.state)
            assertTrue(row.payloadJson.contains("login-1"))
            assertTrue(row.payloadJson.contains(command.method))
            assertFalse(row.payloadJson.contains("proof"))
            assertEquals(scope, handle.scope)
            repo.completePersonalWrite(handle.copy(command = PersonalWrite.Rating("wrong", 1)))
            assertEquals(row, db.dirtyOperationDao().getById(handle.opId))
            repo.completePersonalWrite(handle)
            assertNull(db.dirtyOperationDao().getById(handle.opId))
        }
        assertEquals(true, db.contentItemStateDao().get("server", "", "profile", "item")?.watched)
        assertNull(db.contentItemStateDao().get("server", "", "profile", "item")?.ratingValue)
    }

    @Test fun unresolvedWriteIsSupersededByTheNextWriteAndNeverProjects() = runTest {
        val stale = assertNotNull(repo().beginPersonalWrite(PersonalWrite.Rating("item", 3)))
        val next = assertNotNull(repo().beginPersonalWrite(PersonalWrite.Rating("item", 4)))
        assertNull(db.dirtyOperationDao().getById(stale.opId))
        assertNotNull(db.dirtyOperationDao().getById(next.opId))
        repo().completePersonalWrite(stale) // late acknowledgement of a superseded attempt
        assertNull(db.contentItemStateDao().get("server", "", "profile", "item"))
        repo().abandonPersonalWrite(next)
        assertEquals(0, db.dirtyOperationDao().count())
        assertNull(db.contentItemStateDao().get("server", "", "profile", "item"))
    }

    @Test fun aRatingAndAWatchedChangeOfOneTitleBothSettleInEitherOrder() = runTest {
        for (watchedStartsFirst in listOf(true, false)) for (watchedAnswersFirst in listOf(true, false)) {
            val case = "watched starts first: $watchedStartsFirst, answers first: $watchedAnswersFirst"
            val item = "item-$watchedStartsFirst-$watchedAnswersFirst"
            val repo = repo()
            repo.completePersonalWrite(assertNotNull(repo.beginPersonalWrite(PersonalWrite.Watched(item, true))))

            val writes = listOf(PersonalWrite.Watched(item, false), PersonalWrite.Rating(item, 8))
            val (watched, rating) = (if (watchedStartsFirst) writes else writes.reversed())
                .map { assertNotNull(repo.beginPersonalWrite(it), case) }
                .sortedBy { it.command is PersonalWrite.Rating }
            for (answered in if (watchedAnswersFirst) listOf(watched, rating) else listOf(rating, watched)) {
                repo.completePersonalWrite(answered)
            }

            val saved = db.contentItemStateDao().get("server", "", "profile", item)
            assertEquals(false, saved?.watched, case)
            assertEquals(8, saved?.ratingValue, case)
            assertEquals(0, db.dirtyOperationDao().count(), case)
        }
    }

    @Test fun acknowledgementCannotOverwriteNewerLocalProjectionOrResume() = runTest {
        val repo = repo()
        val handle = assertNotNull(repo.beginPersonalWrite(PersonalWrite.Watched("item", true)))
        val newer = org.siloserver.silo.common.data.db.entity.ContentItemStateEntity(
            "server", "", "profile", "item", false, 5, null, Long.MAX_VALUE, null)
        db.contentItemStateDao().upsert(newer)
        repo.recordPosition("item", 7, 75.0, 100.0)
        repo.completePersonalWrite(handle)
        assertEquals(newer, db.contentItemStateDao().get("server", "", "profile", "item"))
        assertEquals(75.0, db.userItemStateDao().get("server", "", "profile", "item", 7)?.positionSeconds)
        assertNull(db.dirtyOperationDao().getById(handle.opId))
    }
}
