package org.siloserver.silo.common.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.AuthScopeSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
class RoomHomeCacheRepositoryTest {

    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        SiloDatabase::class.java,
    ).allowMainThreadQueries().build()

    private var scope: AuthScopeSnapshot? = AuthScopeSnapshot("s1", "p1", "https://s1.example", null)

    private val repo = RoomHomeCacheRepository(
        db = db,
        snapshotProvider = { scope },
        now = { 1000L },
    )

    @Test
    fun scopedHomeRejectsReplacementAuthority() = runTest {
        val owner = scope!!
        val rows = listOf(section("row", "item"))
        repo.cacheHomeV2(rows, owner, readAtMs = 1L)
        assertEquals(rows, repo.getCachedHomeV2(owner)?.sections)
        // When its server read started, not when it was saved.
        assertEquals(1L, repo.getCachedHomeV2(owner)?.cachedAtMs)
        scope = owner.copy(profileToken = "new")
        assertNull(repo.getCachedHomeV2(scope!!)); assertNull(repo.getCachedHomeV2(owner))
        repo.cacheHomeV2(rows, owner, readAtMs = 1L)
        assertNull(repo.getCachedHomeV2(scope!!))
        scope = owner.copy(credentialEpoch = 2)
        assertNull(repo.getCachedHomeV2(scope!!))
    }

    @AfterTest
    fun tearDown() = db.close()

    private fun section(id: String, item: String) = ResolvedSection(
        id = id,
        sectionType = "continue_watching",
        title = "Continue Watching",
        items = listOf(SectionItem(contentId = item, type = "movie", title = "Movie $item")),
    )

    @Test
    fun oversizedHomeIsNotCachedAndDropsPriorRow() = runTest {
        val owner = scope!!
        // A good small cache exists first.
        repo.cacheHomeV2(listOf(section("s-cw", "c1")), owner, readAtMs = 1L)
        assertEquals(1, repo.getCachedHomeV2(owner)?.sections?.size)

        // An oversized layout (> ~1.5MB serialized) must NOT be stored — a row
        // that big overflows SQLite's ~2MB CursorWindow and throws
        // SQLiteBlobTooBigException on the next read. It should be skipped and
        // the prior row dropped, so getCachedHomeV2 cleanly returns null.
        val bigTitle = "x".repeat(2_000)
        val huge = listOf(
            ResolvedSection(
                id = "big",
                sectionType = "row",
                title = "Big",
                items = (0 until 1_000).map {
                    SectionItem(contentId = "c$it", type = "movie", title = bigTitle)
                },
            ),
        )
        repo.cacheHomeV2(huge, owner, readAtMs = 1L)
        assertNull(repo.getCachedHomeV2(owner))
    }
}
