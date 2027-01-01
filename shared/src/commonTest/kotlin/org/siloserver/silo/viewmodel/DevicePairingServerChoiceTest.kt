package org.siloserver.silo.viewmodel

import org.siloserver.silo.repository.RecentSecondFactor
import org.siloserver.silo.model.auth.SecondFactorChallenge
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.auth.DeviceLoginDecisionResponse
import org.siloserver.silo.model.auth.DeviceLoginLookupResponse
import org.siloserver.silo.model.auth.DeviceLoginPollResponse
import org.siloserver.silo.model.auth.DeviceLoginStartResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.DeviceLoginApi
import org.siloserver.silo.repository.DeviceLoginRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Sign in a TV": a typed code is looked up on ONE chosen server (the active
 * one preselected), never on every saved server; a miss says so and offers
 * the others.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DevicePairingServerChoiceTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val home = DeviceApprovalServer("a", "https://home.example", "Home", isActive = true)
    private val cabin = DeviceApprovalServer("b", "https://cabin.example", "Cabin")

    private class ScopedApi(private val codesOn: Map<String, String>) : DeviceLoginApi {
        val lookedUpOn = mutableListOf<String>()
        val approvedOn = mutableListOf<Pair<String, String>>()

        /** The account each scoped call named; null is the server's current one. */
        val lookedUpAs = mutableListOf<String?>()
        val approvedAs = mutableListOf<String?>()
        var unscopedLookups = 0

        override suspend fun lookupDeviceLoginForScope(scope: AuthScopeSnapshot, code: String): ApiResult<DeviceLoginLookupResponse> {
            lookedUpOn += scope.serverId
            lookedUpAs += scope.accountId
            return if (codesOn[code] == scope.serverId) {
                ApiResult.Success(
                    DeviceLoginLookupResponse(
                        status = "pending",
                        userCode = "4821-7730",
                        deviceName = "Living Room TV",
                        devicePlatform = "android-tv",
                        serverName = "Home",
                    ),
                )
            } else {
                ApiResult.Error(404, "not_found", "Device login request not found")
            }
        }

        override suspend fun approveDeviceLoginForScope(scope: AuthScopeSnapshot, code: String): ApiResult<DeviceLoginDecisionResponse> {
            approvedOn += scope.serverId to code
            approvedAs += scope.accountId
            return ApiResult.Success(DeviceLoginDecisionResponse("approved"))
        }

        /** A typed code, a QR code or a link says nothing about where the TV is. */
        override suspend fun approveNearbyDeviceLoginForScope(scope: AuthScopeSnapshot, code: String) = error("not nearby")

        override suspend fun lookupDeviceLogin(token: String?, code: String?): ApiResult<DeviceLoginLookupResponse> {
            unscopedLookups++
            return ApiResult.Error(404, "not_found", "Device login request not found")
        }
        override suspend fun approveDeviceLogin(token: String?, code: String?): ApiResult<DeviceLoginDecisionResponse> = error("unscoped")
        override suspend fun denyDeviceLogin(token: String?, code: String?): ApiResult<DeviceLoginDecisionResponse> = error("unscoped")
        override suspend fun startDeviceLogin(deviceName: String?, devicePlatform: String?): ApiResult<DeviceLoginStartResponse> = error("unused")
        override suspend fun pollDeviceLogin(deviceCode: String): ApiResult<DeviceLoginPollResponse> = error("unused")
    }

    /** The account each server's own scope reads; a missing entry is a failed read. */
    private val accounts = mutableMapOf("a" to "laura")

    private fun servers(vararg list: DeviceApprovalServer) = object : DeviceApprovalServers {
        override suspend fun list() = list.toList()
        override fun scope(server: DeviceApprovalServer, accountId: String?) =
            AuthScopeSnapshot(server.id, null, server.url, null, accountId = accountId)
        override suspend fun accountName(server: DeviceApprovalServer, accountId: String?): String? =
            accounts[accountId ?: server.id]
    }

    @Test
    fun activeServerIsPreselectedAndTheCodeIsLookedUpThereOnly() = runTest {
        val api = ScopedApi(mapOf("48217730" to "a"))
        val vm = DevicePairingViewModel(DeviceLoginRepository(api), null, null, servers(cabin, home))
        assertEquals("a", vm.uiState.value.selectedServerId)
        assertEquals("laura", vm.uiState.value.accountName)

        vm.onCodeChanged("4821 7730")
        assertEquals("48217730", vm.uiState.value.code)
        vm.lookup()
        assertEquals(listOf("a"), api.lookedUpOn)
        assertEquals("Living Room TV", vm.uiState.value.lookup?.deviceName)

        vm.approve()
        assertEquals(listOf("a" to "48217730"), api.approvedOn)
        assertEquals("approved", vm.uiState.value.completedStatus)
    }

    /** Older servers issue letter codes; the phone's code field must still take them as typed. */
    @Test
    fun aLetterCodeFromAnOlderServerIsTypedAndLookedUp() = runTest {
        val api = ScopedApi(mapOf("ABCDEFGH" to "a"))
        val vm = DevicePairingViewModel(DeviceLoginRepository(api), null, null, servers(cabin, home))
        vm.onCodeChanged("abcd-efgh")
        assertEquals("ABCDEFGH", vm.uiState.value.code)
        vm.lookup()
        assertEquals(listOf("a"), api.lookedUpOn)
        assertEquals("Living Room TV", vm.uiState.value.lookup?.deviceName)
    }

    @Test
    fun aTokenLinkUsesTheActiveServerWithoutAChooserOrOtherServers() = runTest {
        val api = ScopedApi(emptyMap())
        val vm = DevicePairingViewModel(DeviceLoginRepository(api), "tok", null, servers(cabin, home), initialServerId = "b")
        assertEquals("a", vm.uiState.value.selectedServerId, "the card names the server the token goes to")
        assertEquals(false, vm.uiState.value.canChooseServer)
        assertEquals(1, api.unscopedLookups)
        assertEquals(DevicePairingError.NotFound, vm.uiState.value.error)
        assertEquals(false, vm.uiState.value.notFound, "no 'Try <server>' for a token")

        vm.selectServer("b")
        assertEquals("a", vm.uiState.value.selectedServerId)
        assertEquals(1, api.unscopedLookups)
    }

    @Test
    fun aLinkNamingAnotherSavedServerApprovesThereOnly() = runTest {
        accounts["b"] = "laura.cabin"
        val api = ScopedApi(mapOf("48217730" to "b"))
        val vm = DevicePairingViewModel(
            DeviceLoginRepository(api), null, "48217730", servers(home, cabin),
            initialServerId = "b", lockServer = true,
        )
        assertEquals("b", vm.uiState.value.selectedServerId)
        assertEquals(false, vm.uiState.value.canChooseServer, "the link named the server")
        assertEquals(listOf("b"), api.lookedUpOn)

        vm.approve()
        assertEquals(listOf("b" to "48217730"), api.approvedOn, "approved with that server's own scope")
        assertEquals(0, api.unscopedLookups)
    }

    @Test
    fun aLockedServerThisPhoneIsntSignedInToAsksToSignInRatherThanTryingAnother() = runTest {
        val api = ScopedApi(mapOf("48217730" to "a"))
        val vm = DevicePairingViewModel(
            DeviceLoginRepository(api), null, "48217730", servers(home),
            initialServerId = "b", lockServer = true,
        )
        assertEquals(DevicePairingError.SignInFirst, vm.uiState.value.error)
        assertNull(vm.uiState.value.selectedServerId)
        assertEquals(emptyList(), api.lookedUpOn, "never looked up on the active server instead")
        assertEquals(0, api.unscopedLookups)

        vm.lookup()
        vm.approve()
        assertEquals(emptyList(), api.lookedUpOn)
        assertEquals(emptyList(), api.approvedOn)
    }

    @Test
    fun anUnreadableAccountOnAnotherServerHoldsApprovalUntilARetryReadsIt() = runTest {
        val api = ScopedApi(mapOf("48217730" to "b"))
        val vm = DevicePairingViewModel(
            DeviceLoginRepository(api), null, "48217730", servers(home, cabin),
            initialServerId = "b", lockServer = true,
        )
        assertEquals("Living Room TV", vm.uiState.value.lookup?.deviceName)
        assertNull(vm.uiState.value.accountName)
        assertTrue(vm.uiState.value.accountUnconfirmed, "the card says it couldn't confirm the account")
        assertEquals(false, vm.uiState.value.canApprove)
        assertEquals(true, vm.uiState.value.canDecide, "declining is still possible")
        vm.approve()
        assertEquals(emptyList(), api.approvedOn, "never approved for an account nobody saw")

        accounts["b"] = "laura.cabin"
        vm.retryAccount()
        assertEquals("laura.cabin", vm.uiState.value.accountName)
        assertEquals(false, vm.uiState.value.accountUnconfirmed)
        vm.approve()
        assertEquals(listOf("b" to "48217730"), api.approvedOn)
    }

    /** "Not you?": the TV signs in as the chosen account, and only once the server has named it. */
    @Test
    fun anotherAccountApprovesWithItsOwnCredentialsOnceNamed() = runTest {
        val api = ScopedApi(mapOf("48217730" to "a"))
        val vm = DevicePairingViewModel(DeviceLoginRepository(api), null, "48217730", servers(home, cabin))

        vm.useAccount("sam-local")
        assertEquals("Living Room TV", vm.uiState.value.lookup?.deviceName, "the request stays on the card")
        assertNull(vm.uiState.value.accountName, "never the previous account's name")
        assertTrue(vm.uiState.value.accountUnconfirmed)
        vm.approve()
        assertEquals(emptyList(), api.approvedOn, "never approved for an account nobody saw")

        accounts["sam-local"] = "sam"
        vm.retryAccount()
        assertEquals("sam", vm.uiState.value.accountName)
        vm.approve()
        assertEquals(listOf<String?>("sam-local"), api.approvedAs)
        assertEquals(listOf(null, "sam-local"), api.lookedUpAs.take(2))
    }

    @Test
    fun anAccountWithABlankNameIsNotNamedSoItNeverApproves() = runTest {
        accounts["sam-local"] = "  "
        val api = ScopedApi(mapOf("48217730" to "a"))
        val vm = DevicePairingViewModel(DeviceLoginRepository(api), null, "48217730", servers(home, cabin))

        vm.useAccount("sam-local")
        assertNull(vm.uiState.value.accountName)
        assertEquals(false, vm.uiState.value.canApprove)
        vm.approve()
        assertEquals(emptyList(), api.approvedOn)
    }

    @Test
    fun anotherServerOrCodeGoesBackToTheAccountInUse() = runTest {
        accounts["sam-local"] = "sam"
        val api = ScopedApi(mapOf("48217730" to "a"))
        val vm = DevicePairingViewModel(DeviceLoginRepository(api), null, "48217730", servers(home, cabin))

        vm.useAccount("sam-local")
        vm.onCodeChanged("48217730")
        vm.lookup()
        assertNull(vm.uiState.value.approvingAccountId)
        assertEquals("laura", vm.uiState.value.accountName)

        vm.useAccount("sam-local")
        vm.selectServer("b")
        assertNull(vm.uiState.value.approvingAccountId)
        assertNull(api.lookedUpAs.last())
    }

    /** A code step for a request that left the card would approve a device nobody sees any more. */
    @Test
    fun anotherCodeBeforeTheRefusalAsksForNoCodeAndApprovesNothing() = runTest {
        for (leave in listOf<(DevicePairingViewModel) -> Unit>({ it.onCodeChanged("1111 2222") }, { it.selectServer("b") }, { it.viewModelScope.cancel() })) {
            val api = ScopedApi(mapOf("48217730" to "a"))
            val refusal = CompletableDeferred<Unit>()
            val refusing = object : DeviceLoginApi by api {
                override suspend fun approveDeviceLoginForScope(scope: AuthScopeSnapshot, code: String): ApiResult<DeviceLoginDecisionResponse> {
                    api.approvedOn += scope.serverId to code
                    refusal.await()
                    return ApiResult.Error(403, "recent_second_factor_required", "", secondFactor = SecondFactorChallenge(methods = listOf("totp")))
                }
            }
            val factor = RecentSecondFactor({ _, _ -> ApiResult.Success(Unit) }, { null }, nowMillis = { 0 })
            var asked = false
            backgroundScope.launch(dispatcher) { factor.prompt.collect { if (it != null) asked = true } }
            val vm = DevicePairingViewModel(DeviceLoginRepository(refusing, secondFactor = factor), null, null, servers(cabin, home))
            vm.onCodeChanged("4821 7730"); vm.lookup(); vm.approve()
            leave(vm)
            refusal.complete(Unit)
            assertEquals(false, asked)
            assertEquals(1, api.approvedOn.size)
            if (vm.viewModelScope.isActive) {
                assertEquals(false, vm.uiState.value.isSubmitting)
                assertEquals(false, vm.uiState.value.error is DevicePairingError.Server)
            }
        }
    }
}
