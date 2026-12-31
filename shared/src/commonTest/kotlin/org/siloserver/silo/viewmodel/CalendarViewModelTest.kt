package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.calendar.CalendarDay
import org.siloserver.silo.model.calendar.CalendarItem
import org.siloserver.silo.model.calendar.CalendarItemType
import org.siloserver.silo.model.calendar.CalendarResponse
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.CalendarApi
import org.siloserver.silo.repository.CalendarRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(api: FakeCalendarApi, timezone: () -> String = { "Europe/Amsterdam" }) = CalendarViewModel(
        repository = CalendarRepository(api),
        timezoneProvider = timezone,
        todayProvider = { "2026-06-12" },
    )

    @Test
    fun `replacement PIN never reuses cached days and late owner cannot publish`() = runTest(dispatcher) {
        val day = CalendarDay("2026-06-09", listOf(stubItem("old")))
        val api = FakeCalendarApi(ApiResult.Success(CalendarResponse(listOf(day))))
        val vm = viewModel(api)
        assertTrue(vm.uiState.value.days.isNotEmpty())
        api.owner = api.owner.copy(profileToken = "replacement")
        api.result = ApiResult.NetworkError(IllegalStateException("offline"))
        vm.load()
        assertTrue(vm.uiState.value.days.isEmpty())
        api.result = ApiResult.Success(CalendarResponse(listOf(day)))
        api.beforeAnswer = { api.owner = api.owner.copy(identityGeneration = 2) }
        vm.refresh()
        assertTrue(vm.uiState.value.days.isEmpty())
        assertFalse(vm.uiState.value.isRefreshing)
    }

    @Test
    fun `coming back in another timezone reads the week again in it`() = runTest(dispatcher) {
        var timezone = "Europe/Amsterdam"
        val api = FakeCalendarApi(ApiResult.Success(CalendarResponse(listOf(CalendarDay("2026-06-09", listOf(stubItem("old")))))))
        val vm = viewModel(api) { timezone }
        vm.onShown()

        timezone = "Asia/Tokyo"
        // Offline, so days grouped by the old zone could only come from the cache.
        api.result = ApiResult.NetworkError(IllegalStateException("offline"))
        vm.onShown()

        assertEquals(listOf<String?>("Europe/Amsterdam", "Asia/Tokyo"), api.timezones)
        assertTrue(vm.uiState.value.days.isEmpty())
    }

    @Test
    fun `a failed refresh in another timezone drops the days of the old one`() = runTest(dispatcher) {
        var timezone = "Asia/Tokyo"
        val api = FakeCalendarApi(ApiResult.Success(CalendarResponse(listOf(CalendarDay("2026-06-09", listOf(stubItem("old")))))))
        val vm = viewModel(api) { timezone }
        vm.onShown()
        api.result = ApiResult.NetworkError(IllegalStateException("offline"))

        // The same zone keeps its rows.
        vm.refresh()
        assertEquals(1, vm.uiState.value.days.size)

        timezone = "Europe/Amsterdam"
        vm.refresh()
        assertTrue(vm.uiState.value.days.isEmpty())
        assertNotNull(vm.uiState.value.error)
    }
}

private class FakeCalendarApi(
    var result: ApiResult<CalendarResponse>,
) : CalendarApi {
    var owner = AuthScopeSnapshot("server", "profile", "https://example.invalid", "pin", identityGeneration = 1)
    override suspend fun capture() = owner
    override suspend fun current(owner: AuthScopeSnapshot): Boolean = this.owner == owner

    /** Optional suspension point before answering, to hold a request in flight. */
    var beforeAnswer: suspend () -> Unit = {}
    val timezones = mutableListOf<String?>()

    override suspend fun getCalendar(
        start: String,
        end: String,
        filter: String,
        libraryId: Int?,
        timezone: String?,
        owner: AuthScopeSnapshot,
    ): ApiResult<CalendarResponse> {
        timezones += timezone
        beforeAnswer()
        return result
    }
}

private fun stubItem(id: String): CalendarItem = CalendarItem(
    contentId = id,
    type = CalendarItemType.Movie,
    title = "Title $id",
    airDate = "2026-06-09",
    localAirDate = "2026-06-09",
)
