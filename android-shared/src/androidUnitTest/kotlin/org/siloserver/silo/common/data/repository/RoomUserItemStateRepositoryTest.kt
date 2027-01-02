package org.siloserver.silo.common.data.repository

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.entity.ContentItemStateEntity
import org.siloserver.silo.common.data.sync.OutboxOperation
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.port.PlaybackWriteScope
import org.siloserver.silo.repository.port.TrackSelectionFingerprintUpdate
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.repository.port.PersonalWrite
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
class RoomUserItemStateRepositoryTest {

    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        SiloDatabase::class.java,
    ).allowMainThreadQueries().build()

    private var nextId = 0
    private var currentSnapshot: AuthScopeSnapshot? =
        AuthScopeSnapshot("s1", "p1", "https://s1.example", "pt")
    private val repo = RoomUserItemStateRepository(
        db = db,
        snapshotProvider = { currentSnapshot },
        now = { 1000L },
        idGenerator = { "id-${nextId++}" },
    )

    @AfterTest
    fun tearDown() = db.close()

    @Test
    fun remoteWatchReadsDeferOnlyToPendingOrNewerLocalWrites() = runTest {
        db.contentItemStateDao().upsert(
            ContentItemStateEntity("s1", "", "p1", "c1", true, null, null, 1000L, null, watchedUpdatedAtMs = 1000L),
        )
        assertEquals(emptySet(), repo.contentIdsWithPendingOrNewerUserState(listOf("c1"), 2000L))
        assertEquals(setOf("c1"), repo.contentIdsWithPendingOrNewerUserState(listOf("c1"), 500L))
        repo.recordDownload("c2", 7, 5.0, 60.0)
        assertEquals(setOf("c2"), repo.contentIdsWithPendingOrNewerUserState(listOf("c1", "c2"), 2000L))
        currentSnapshot = AuthScopeSnapshot("s1", "p2", "https://s1.example", "pt2")
        assertEquals(emptySet(), repo.contentIdsWithPendingOrNewerUserState(listOf("c1", "c2"), 0L))
    }

    @Test
    fun aWatchedMarkDoesNotWaitForTheLoginInsideItsTransaction() = runBlocking {
        var reads = 0
        val authorities = object : DurableLoginAuthorityProvider {
            // Sign-out holds the login's lock, and can wait for this transaction to end.
            override suspend fun snapshotDurableLoginAuthority(): DurableLoginAuthority {
                if (++reads > 1) awaitCancellation()
                return DurableLoginAuthority("login", currentSnapshot!!)
            }
        }
        val barrier = DefaultIdentityTransitionBarrier()
        val repository = RoomUserItemStateRepository(
            db, { currentSnapshot }, ebookAuthorities = authorities, identityTransitions = barrier,
        )
        assertNotNull(withTimeout(5_000) { repository.beginPersonalWrite(PersonalWrite.Watched("c1", true)) })

        reads = 0
        barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) { }
        assertNull(repository.beginPersonalWrite(PersonalWrite.Watched("c1", true)), "the identity changed")
    }

    @Test
    fun trackChoicesDoNotPreventWatchedResets() = runTest {
        var time = 1000L
        val repository = RoomUserItemStateRepository(db, { currentSnapshot }, now = { time })
        repository.recordDownload("episode", 7, 30.0, 60.0)
        time = 3000L
        repository.recordAudioTrackSelection("episode", 7, "audio")
        // A watched write admitted at 2000 must clear the older progress, even
        // though an unrelated track choice updated the row afterward.
        db.userItemStateDao().clearPlaybackProgressBefore("s1", "", "p1", "episode", 2000L, 4000L)
        assertNull(repository.localPlaybackProgress("episode"))
        val row = db.userItemStateDao().get("s1", "", "p1", "episode", 7)!!
        assertEquals(0.0, row.positionSeconds)
        assertEquals("audio", row.audioFingerprint)
    }

    @Test
    fun scopedPositionRejectsProfileThatIsNoLongerCurrent() = runTest {
        val captured = PlaybackWriteScope("server", "profile-a", null, 4L)
        currentSnapshot = authScope("server", "profile-b", generation = 5L)

        assertFalse(repo.recordPosition(captured, "movie", 7, 42.0, 100.0))
        assertNull(db.userItemStateDao().get("server", "", "profile-a", "movie", 7))
        assertNull(db.userItemStateDao().get("server", "", "profile-b", "movie", 7))
    }

    @Test
    fun recordPositionCoalescesToLatestPerContent() = runTest {
        repo.recordDownload("c1", fileId = 7, positionSeconds = 10.0, durationSeconds = 3600.0)
        repo.recordDownload("c1", fileId = 7, positionSeconds = 99.0, durationSeconds = 3600.0)
        assertEquals(1, db.dirtyOperationDao().count())
        val op = db.dirtyOperationDao().dueBatch("s1", "", "p1", nowMs = 2000L, limit = 10).single()
        assertEquals(99.0, OutboxOperation.decodePositionPayload(op.payloadJson).first)
    }

    @Test
    fun aDownloadSampleInTheEndCreditsSyncsAsPlayedToTheEnd() = runTest {
        repo.recordDownload("c1", fileId = 7, positionSeconds = 1160.0, durationSeconds = 1304.0, reachedEndCredits = true)

        val op = db.dirtyOperationDao().dueBatch("s1", "", "p1", nowMs = 2000L, limit = 10).single()
        assertEquals(1304.0 to 1304.0, OutboxOperation.decodePositionPayload(op.payloadJson))
        // Offline, the title still resumes where the viewer stopped.
        assertEquals(1160.0, repo.localPlaybackProgress("c1")?.positionSeconds)
    }

    @Test
    fun audiobookSnapshotsStayLocalAndNeverOverrideTheServer() = runTest {
        repo.recordPosition("book", fileId = 3, positionSeconds = 50.0, durationSeconds = 3600.0)

        assertEquals(0, db.dirtyOperationDao().count())
        assertNull(repo.localPlaybackProgress("book"))
        assertEquals(50.0, repo.localPositionForContent("book")?.positionSeconds)
    }

    @Test
    fun aSentPositionStandsOnlyOfflineUntilANewSampleIsTaken() = runTest {
        repo.recordDownload("c1", fileId = 7, positionSeconds = 456.0, durationSeconds = 3600.0)
        db.userItemStateDao().markPlaybackProgressSent("s1", "", "p1", "c1", fileId = 7, sampledAtMs = 1000L)

        // The server has it, or may have it: online its answer stands.
        assertNull(repo.localPlaybackProgress("c1"))
        // Offline it is still the newest position this device knows.
        assertEquals(456.0, repo.localPlaybackProgress("c1", includeSent = true)?.positionSeconds)
        assertEquals(456.0, repo.localPositionForContent("c1")?.positionSeconds)

        repo.recordDownload("c1", fileId = 7, positionSeconds = 470.0, durationSeconds = 3600.0)
        assertEquals(470.0, repo.localPlaybackProgress("c1")?.positionSeconds)
    }

    @Test
    fun homeOverlayLookupsHandleMoreIdsThanSqliteAllowsVariables() = runTest {
        // A customized Home can hold well over 999 distinct items; Android 11 and
        // older SQLite rejects a statement with more than 999 bind variables.
        // Robolectric's SQLite allows more, so this guards the merge across
        // batches; the limit itself needs an Android 11-or-older device.
        val ids = (0 until 1_500).map { "c$it" }
        for (id in listOf("c3", "c1400")) {
            db.contentItemStateDao().upsert(ContentItemStateEntity("s1", "", "p1", id, true, null, null, 1000L, null))
        }
        repo.recordDownload("c1400", fileId = 7, positionSeconds = 120.0, durationSeconds = 3600.0)
        repo.recordDownload("c1400", fileId = 8, positionSeconds = 480.0, durationSeconds = 3700.0)

        val states = repo.localContentStates(ids)
        val progress = repo.localPlaybackProgressForContent(ids)

        assertEquals(setOf("c3", "c1400"), states.keys)
        assertEquals(8, progress.getValue("c1400").fileId)
        assertEquals(480.0, progress.getValue("c1400").positionSeconds)
    }

    @Test
    fun recordTrackSelectionCanPreserveAudioWhileReplacingSubtitle() = runTest {
        repo.recordAudioTrackSelection("c1", fileId = 7, audioFingerprint = "old-audio")
        repo.recordSubtitleTrackSelection("c1", fileId = 7, subtitleFingerprint = "old-subtitle")

        repo.recordTrackSelection(
            contentId = "c1",
            fileId = 7,
            audioUpdate = TrackSelectionFingerprintUpdate.Preserve,
            subtitleUpdate = TrackSelectionFingerprintUpdate.Set("new-subtitle"),
        )

        val row = db.userItemStateDao().get("s1", "", "p1", "c1", 7)
        assertEquals("old-audio", row?.audioFingerprint)
        assertEquals("new-subtitle", row?.subtitleFingerprint)
    }

    @Test
    fun delayedTrackSelectionIsRejectedAfterProfileSwitch() = runTest {
        val playbackScope = PlaybackWriteScope(
            serverId = "s1",
            profileId = "p1",
            credentialGenerationId = null,
            identityGeneration = 0L,
        )
        currentSnapshot = AuthScopeSnapshot("s1", "p2", "https://s1.example", "p2-token")

        val accepted = repo.recordTrackSelection(
            scope = playbackScope,
            contentId = "c1",
            fileId = 7,
            audioUpdate = TrackSelectionFingerprintUpdate.Set("old-audio"),
            subtitleUpdate = TrackSelectionFingerprintUpdate.Set("old-subtitle"),
        )

        assertFalse(accepted)
        assertNull(db.userItemStateDao().get("s1", "", "p1", "c1", 7))
        assertNull(db.userItemStateDao().get("s1", "", "p2", "c1", 7))
    }

    @Test
    fun recordPositionRejectsNonFinitePosition() = runTest {
        repo.recordDownload("c1", fileId = 7, positionSeconds = Double.NaN, durationSeconds = 3600.0)
        repo.recordDownload("c1", fileId = 7, positionSeconds = -5.0, durationSeconds = 3600.0)
        // No projection row, no outbox op — invalid values can't poison the drain.
        assertNull(db.userItemStateDao().get("s1", "", "p1", "c1", 7))
        assertEquals(0, db.dirtyOperationDao().count())
    }

    @Test
    fun recordPositionZeroDoesNotClobberAnExistingResume() = runTest {
        // A good resume point is recorded during playback...
        repo.recordDownload("c1", fileId = 7, positionSeconds = 1200.0, durationSeconds = 3600.0)
        // ...then a player-teardown race snapshots position as 0. That stale 0 must
        // NOT overwrite the resume locally or sync SET_POSITION=0 to the server,
        // else re-entering the detail would show "Play" instead of "Resume".
        repo.recordDownload("c1", fileId = 7, positionSeconds = 0.0, durationSeconds = 3600.0)

        assertEquals(1200.0, repo.localPosition("c1", fileId = 7))
        // Only the original 1200s op is queued; the 0 produced no new/overwriting op.
        val op = db.dirtyOperationDao().dueBatch("s1", "", "p1", nowMs = 2000L, limit = 10).single()
        assertEquals(1200.0, OutboxOperation.decodePositionPayload(op.payloadJson).first)
    }

    /** Downloaded playback writes through the scoped overload, which queues the position. */
    private suspend fun RoomUserItemStateRepository.recordDownload(
        contentId: String,
        fileId: Int,
        positionSeconds: Double,
        durationSeconds: Double?,
        reachedEndCredits: Boolean = false,
    ) {
        val scope = checkNotNull(currentSnapshot)
        recordPosition(
            PlaybackWriteScope(scope.serverId, checkNotNull(scope.profileId), scope.credentialGenerationId, scope.identityGeneration),
            contentId, fileId, positionSeconds, durationSeconds,
            reachedEndCredits = reachedEndCredits,
        )
    }

    private fun authScope(
        serverId: String,
        profileId: String?,
        generation: Long,
    ) = AuthScopeSnapshot(
        serverId = serverId,
        profileId = profileId,
        serverUrl = "https://$serverId.example",
        profileToken = "pt",
        identityGeneration = generation,
    )
}
