package org.siloserver.silo.android.ui.screens.downloads

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.repository.DownloadsRepository
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The profile picker opens over the Downloads page, which stays alive under it.
 * Whether the switch comes during the page's first load or long after it, neither
 * the page nor the list the whole app shares may show the last profile's downloads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadsProfileSwitchTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val transitions = DefaultIdentityTransitionBarrier()
    private var profile = DownloadsPageFixture.PROFILE
    private val repository = DownloadsRepository(
        api = OfflineDownloadsApi,
        authorities = object : DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority(
                "login",
                AuthScopeSnapshot(
                    serverId = DownloadsPageFixture.SERVER,
                    profileId = profile,
                    serverUrl = "https://example.invalid",
                    profileToken = null,
                    accountId = DownloadsPageFixture.ACCOUNT,
                    identityGeneration = transitions.generation.value,
                ),
            )
        },
        identityTransitions = transitions,
    )

    private val switchDuringLoad = AtomicBoolean()
    private val fixture by lazy {
        DownloadsPageFixture(
            tmp = tmp,
            repository = repository,
            activeProfile = { profile },
            onReadWatched = { if (switchDuringLoad.getAndSet(false)) switchProfile() },
        )
    }

    @Before
    fun saveOneDownloadForEachProfile() {
        fixture.save(download(1, FIRST_TITLE, bytes = 8))
        fixture.save(download(2, NEXT_TITLE, bytes = 5), profile = NEXT_PROFILE)
    }

    @After
    fun closeDatabase() = fixture.close()

    @Test
    fun aProfileSwitchDuringTheFirstLoadOrAfterItShowsOnlyTheActiveProfilesDownloads() {
        switchDuringLoad.set(true)
        val page = fixture.viewModel()
        val shown = record(page)
        assertShowsOnly(page, shown, NEXT_TITLE, bytes = 5, sharedRecord = "record-2")

        // The main thread has to keep running: the page can hold the lock the switch waits for, and needs that thread to let go of it.
        val switched = page.viewModelScope.launch {
            switchProfile()
            shown.clear()
        }
        settle { switched.isCompleted }
        assertShowsOnly(page, shown, FIRST_TITLE, bytes = 8, sharedRecord = "record-1")
    }

    private fun assertShowsOnly(
        page: DownloadsViewModel,
        shown: List<DownloadsUiState>,
        title: String,
        bytes: Long,
        sharedRecord: String,
    ) {
        settle { titles(page.uiState.value) == listOf(title) && repository.records.value.isNotEmpty() }
        assertEquals(listOf(title), titles(page.uiState.value))
        assertEquals(bytes, page.uiState.value.totalBytesUsed)
        assertEquals(listOf(sharedRecord), repository.records.value.map { it.id })
        assertTrue(
            shown.all { titles(it) in listOf(emptyList(), listOf(title)) && it.totalBytesUsed in listOf(0L, bytes) },
            "the other profile's downloads were shown on the way",
        )
    }

    /** From the first profile to the next, and back. */
    private suspend fun switchProfile() = transitions.changing(IdentityTransitionKind.PROFILE_SWITCH) {
        profile = if (profile == NEXT_PROFILE) DownloadsPageFixture.PROFILE else NEXT_PROFILE
    }

    /** Every state the page shows from here on, not only the last. */
    private fun record(page: DownloadsViewModel): MutableList<DownloadsUiState> {
        val shown = mutableListOf<DownloadsUiState>()
        page.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { page.uiState.collect { shown += it } }
        return shown
    }

    private fun titles(state: DownloadsUiState) = state.sections.flatMap { it.entries }.flatMap { it.recordIds.map { _ -> it.title } }

    /** Runs the page's work until [done], or for as long as a wrong result may need to show itself. */
    private fun settle(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun download(id: Int, title: String, bytes: Long) = DownloadsPageFixture.running(id, DownloadMediaType.Movie, title)
        .let { it.copy(record = it.record.copy(bytesSent = bytes)) }

    private companion object {
        const val NEXT_PROFILE = "next"
        const val FIRST_TITLE = "First profile's movie"
        const val NEXT_TITLE = "Next profile's movie"
    }
}
