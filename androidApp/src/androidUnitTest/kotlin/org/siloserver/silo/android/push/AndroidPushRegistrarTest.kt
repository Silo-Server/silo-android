package org.siloserver.silo.android.push

import android.app.Application
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.notifications.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.PushRegistrationApi
import org.siloserver.silo.repository.PushRegistrationRepository
import kotlin.test.*

// Robolectric for the diagnostics log lines the registrar writes.
@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class, sdk=[28])
class AndroidPushRegistrarTest {
    private var owner = DurableLoginAuthority("login", AuthScopeSnapshot("server","profile","https://example.invalid","pin",identityGeneration=1))
    private val token = "t".repeat(80)
    private val proof = "k".repeat(43)
    /** Logins saved per server, which removal and token rotation act as whatever is active. */
    private val savedLogins = mutableMapOf("server" to "login", "cabin" to "login-cabin", "attic" to "login-attic")
    private val authorities = object : DurableLoginAuthorityProvider {
        override suspend fun snapshotDurableLoginAuthority() = owner
        override suspend fun savedLoginAuthority(serverId: String, profileId: String, profileToken: String?) =
            savedLogins[serverId]?.let {
                val url = if (serverId == "server") "https://example.invalid" else "https://$serverId.invalid"
                DurableLoginAuthority(it, AuthScopeSnapshot.savedLogin(serverId, url, profileId, profileToken, 5))
            }
    }
    private var removedAs: AuthScopeSnapshot? = null
    /** The profile each server holds this device's registration for: it refuses a removal from any other. */
    private val serverProfiles = mutableMapOf<String, String?>()
    private class Store : PushInstallationStore {
        var entries = emptyList<PushInstallation>()
        var onRead: suspend () -> Unit = {}
        var onWrite: suspend () -> Unit = {}
        var broken=false
        override suspend fun read(): List<PushInstallation> { onRead(); check(!broken); return entries }
        override suspend fun write(records: List<PushInstallation>) { onWrite(); check(!broken); entries=records }
    }
    private val store=Store()
    private val generations=mutableListOf<Long>()
    private val keys=mutableListOf<String>()
    private var send: suspend () -> Unit = {}
    private var failCode: Int?=null
    private var failError="refused"
    private var receiptServerId: String?=null
    private var uncertain=false
    private var unreachableUrl: String?=null
    private var capabilityChecks=0
    private var clockMs=1_000_000_000_000L
    private var onAvailable: suspend (AuthScopeSnapshot) -> Unit = {}
    /** The retirement route's answer: 200 retires, null is no answer. A server without the route by default. */
    private var retireStatus: Int? = 404
    /** Each retirement sent: server URL, key and generation. It carries no login at all. */
    private val retirements=mutableListOf<Triple<String,String,Long>>()
    private var onRetire: suspend () -> Unit = {}
    private val api=object : PushRegistrationApi {
        override suspend fun capability(owner: AuthScopeSnapshot): ApiResult<PushRegistrationCapability> {
            capabilityChecks++; onAvailable(owner)
            return ApiResult.Success(PushRegistrationCapability(true,true,installationResetAvailable=true))
        }
        override suspend fun register(request: PushDeviceRegisterRequest,key:String,generation:Long,owner:AuthScopeSnapshot):ApiResult<PushDeviceRegisterResponse> {
            val record=store.entries.single { it.serverUrl==owner.serverUrl }
            assertEquals(generation,record.generation) // durable before dispatch
            assertEquals(request,record.intent.registration)
            generations+=generation; keys+=key; send()
            failCode?.let { return ApiResult.Error(it,failError,"") }
            if(owner.serverUrl!=unreachableUrl) serverProfiles[owner.serverUrl]=owner.profileId
            if(uncertain || owner.serverUrl==unreachableUrl) return ApiResult.NetworkError(IllegalStateException("lost reply"))
            return ApiResult.Success(PushDeviceRegisterResponse("r$generation",request.pushMode,generation.toString(),"d$generation",receiptServerId))
        }
        override suspend fun delete(deviceId:String,key:String,generation:Long,owner:AuthScopeSnapshot):ApiResult<Unit> {
            generations+=generation; keys+=key; removedAs=owner; send()
            if(serverProfiles[owner.serverUrl].let { it!=null && it!=owner.profileId }) return ApiResult.Error(409,"conflict","")
            return if(uncertain) ApiResult.NetworkError(IllegalStateException("lost reply")) else ApiResult.Success(Unit)
        }
        override suspend fun retire(serverUrl:String,deviceId:String,key:String,generation:Long):ApiResult<Unit> {
            val record=store.entries.single { it.serverUrl==serverUrl }
            assertEquals(generation,record.retirement?.generation) // durable before dispatch
            assertNull(record.intent.registration); assertEquals("device",deviceId)
            retirements+=Triple(serverUrl,key,generation); onRetire()
            return when(val status=retireStatus) {
                null -> ApiResult.NetworkError(IllegalStateException("no answer"))
                200 -> ApiResult.Success(Unit)
                else -> ApiResult.Error(status,"","")
            }
        }
        override suspend fun reset(deviceId:String,key:String,owner:AuthScopeSnapshot):ApiResult<Boolean> {
            resets+=owner.serverUrl; return ApiResult.Success(true)
        }
    }
    /** The server URL of each installation reset sent. */
    private val resets=mutableListOf<String>()
    private fun registrar(provider: AndroidPushTokenProvider=object:AndroidPushTokenProvider { override suspend fun token()=token }) =
        AndroidPushRegistrar(provider,PushRegistrationRepository(api),{"device"},authorities,store,{proof},{clockMs},{ if(it in unanswered) awaitCancellation(); deployments[it] })
    /** Saved servers that never say which deployment they are. */
    private val unanswered=mutableSetOf<String>()
    /** The deployment identity known for each saved server. */
    private val deployments=mutableMapOf<String,String>()
    /** Makes the stored records look as an app version from before login-session binding left them. */
    private fun upgradedFromOlderApp() { store.entries=store.entries.map { it.copy(loginSessionBound=false) } }
    /** Registers with the saved server "cabin" as an older app would have, then makes another server active. */
    private suspend fun savedServerAwaitingBinding() {
        val cabin=DurableLoginAuthority("login-cabin",AuthScopeSnapshot.savedLogin("cabin","https://cabin.invalid","cabin-profile","cabin-pin",5))
        registrar().registerToken(token,cabin.also { owner=it }); upgradedFromOlderApp()
        owner=DurableLoginAuthority("login", AuthScopeSnapshot("server","profile","https://example.invalid","pin",identityGeneration=1))
    }
    @Test fun anUpgradedInstallRegistersOnceAtANewerGenerationThenStops()=runTest {
        registrar().registerToken(token); upgradedFromOlderApp()
        assertIs<ApiResult.Success<*>>(registrar().registerIfAvailable())
        assertEquals(listOf(1L,2L),generations); assertEquals(setOf(proof),keys.toSet())
        // Neither this launch nor one after a process restart sends it again.
        registrar().registerIfAvailable(); registrar().registerIfAvailable()
        assertEquals(listOf(1L,2L),generations)
    }
    @Test fun aRebindThatFailsIsRetriedExactlyAcrossRestartsUntilItLands()=runTest {
        registrar().registerToken(token); upgradedFromOlderApp()
        uncertain=true; registrar().registerIfAvailable()
        uncertain=false; failCode=503; registrar().registerIfAvailable(); failCode=null
        assertFalse(store.entries.single().acknowledged); assertNull(store.entries.single().refusal)
        registrar().registerIfAvailable(); registrar().registerIfAvailable()
        assertEquals(listOf(1L,2L,2L,2L),generations); assertTrue(store.entries.single().acknowledged)
    }
    @Test fun aRefusedRebindKeepsTheRegistrationTheServerStillHolds()=runTest {
        registrar().registerToken(token); upgradedFromOlderApp()
        failCode=403; registrar().registerIfAvailable(); failCode=null
        val record=store.entries.single()
        assertEquals(1L,record.generation); assertTrue(record.acknowledged); assertTrue(record.deliversPushes)
        registrar().registerIfAvailable(); assertEquals(listOf(1L,2L),generations)
        // Sign-out still removes it, at the generation the refused rebind used, which the server never applied.
        assertIs<ApiResult.Success<Unit>>(registrar().unregisterDevice("server").result)
        assertEquals(listOf(1L,2L,2L),generations)
    }
    @Test fun anUncertainRebindRefusedOnReplayStaysReadAndRemovable()=runTest {
        registrar().registerToken(token); upgradedFromOlderApp()
        uncertain=true; registrar().registerIfAvailable(); uncertain=false
        failCode=403; registrar().registerIfAvailable(); failCode=null
        val record=store.entries.single()
        assertNull(record.refusal); assertTrue(record.deliversPushes); assertEquals(2L,record.generation); assertFalse(record.acknowledged)
        // Sign-out removes it above the generation the replay used, whichever one the server holds.
        assertIs<ApiResult.Success<Unit>>(registrar().unregisterDevice("server").result)
        assertEquals(listOf(1L,2L,2L,3L),generations)
    }
    @Test fun aProfileSwitchDuringAnUncertainRebindSupersedesIt()=runTest {
        registrar().registerToken(token); upgradedFromOlderApp()
        uncertain=true; registrar().registerIfAvailable(); uncertain=false
        owner=owner.copy(scope=owner.scope.copy(profileId="kids",profileToken="kids-pin",identityGeneration=2))
        assertIs<ApiResult.Success<*>>(registrar().registerIfAvailable())
        assertEquals(listOf(1L,2L,3L),generations); assertEquals("kids",store.entries.single().intent.profileId)
    }
    @Test fun aSavedServerNowOnAnotherLoginIsNotRebound()=runTest {
        savedServerAwaitingBinding()
        savedLogins["cabin"]="login-other-account"; generations.clear()
        registrar().registerOtherServersIfBehind()
        assertEquals(emptyList(),generations); assertEquals("login-cabin",store.entries.single().intent.loginId)
    }
    @Test fun unchangedIntentDoesNotAdvanceAndChangedTokenRemovalAndLoginKeepProof() = runTest {
        val r=registrar()
        assertIs<ApiResult.Success<*>>(r.registerToken(token)); r.registerToken(token)
        assertEquals(listOf(1L),generations)
        r.registerToken("n".repeat(80)); r.unregisterDevice("server").result
        owner=owner.copy(loginId="next",scope=owner.scope.copy(identityGeneration=2))
        r.registerToken(token)
        assertEquals(listOf(1L,2L,3L,4L),generations); assertEquals(setOf(proof),keys.toSet())
    }
    @Test fun removalActsAsTheRegisteredProfileNotWhoeverIsActive()=runTest {
        val r=registrar(); r.registerToken(token)
        // The server refuses a removal from any other profile, and a refusal is kept for good.
        owner=owner.copy(scope=owner.scope.copy(profileId="other",profileToken="other-pin",identityGeneration=2))
        assertIs<ApiResult.Success<Unit>>(r.unregisterDevice("server").result)
        assertEquals("profile",removedAs?.profileId); assertEquals("pin",removedAs?.profileToken)
        val record=store.entries.single()
        assertNull(record.intent.registration); assertTrue(record.acknowledged); assertEquals(listOf(1L,2L),generations)
        assertIs<ApiResult.Error>(r.unregisterDevice("elsewhere").result); assertEquals(listOf(1L,2L),generations)
    }
    @Test fun uncertaintyAndRestartReplayExactIntentOnlyForOriginalDurableOwner()=runTest {
        uncertain=true; registrar().registerToken(token)
        val pending=store.entries.single()
        owner=owner.copy(scope=owner.scope.copy(identityGeneration=10,credentialEpoch=7)) // same persisted login on restart
        uncertain=false; registrar().registerToken(token)
        assertEquals(listOf(1L,1L),generations); assertEquals(pending.intent,store.entries.single().intent)
        assertTrue(store.entries.single().acknowledged)
    }
    @Test fun changedIntentCannotRebaseAnUncertainRegistrationButAnotherLoginTakesItOver()=runTest {
        uncertain=true; val r=registrar(); r.registerToken(token)
        // The login that sent it cannot rebase it onto a changed intent: it stays pending as sent.
        assertFalse(r.registerToken("n".repeat(80)) is ApiResult.Success)
        val sentByLogin=generations.toList()
        assertEquals("login",store.entries.single().intent.loginId)
        assertEquals(token,store.entries.single().intent.registration!!.token)
        // Another login on that server takes the installation over (spec §7): same key,
        // the next generation, the new owner, whether or not the uncertain one landed.
        uncertain=false
        owner=owner.copy(loginId="replacement",scope=owner.scope.copy(identityGeneration=2))
        assertIs<ApiResult.Success<*>>(registrar().registerToken(token))
        assertEquals(sentByLogin+(sentByLogin.max()+1),generations); assertEquals(setOf(proof),keys.toSet())
        val record=store.entries.single()
        assertEquals("replacement",record.intent.loginId); assertTrue(record.acknowledged)
    }
    @Test fun theNextLoginSupersedesARemovalThatSignOutLeftUncertain()=runTest {
        val r=registrar(); r.registerToken(token)
        uncertain=true; assertFalse(r.unregisterDevice("server").result is ApiResult.Success)
        uncertain=false
        owner=owner.copy(loginId="next",scope=owner.scope.copy(profileId="kids",profileToken="kids-pin",identityGeneration=2))
        assertIs<ApiResult.Success<*>>(r.registerToken(token))
        assertEquals(listOf(1L,2L,3L),generations); assertEquals(setOf(proof),keys.toSet())
        val record=store.entries.single()
        assertEquals("next",record.intent.loginId); assertTrue(record.acknowledged)
    }
    @Test fun aRotatedTokenReachesEachOtherSavedServerAsItsOwnLoginWhenOneFails()=runTest {
        val r=registrar(); r.registerToken(token)
        val home=owner
        owner=DurableLoginAuthority("login-cabin",AuthScopeSnapshot("cabin","adult","https://cabin.invalid","adult-pin",identityGeneration=2))
        r.registerToken(token)
        owner=home.copy(scope=home.scope.copy(identityGeneration=3))
        unreachableUrl=home.scope.serverUrl
        r.registerRotatedToken("n".repeat(80))
        val cabin=store.entries.single { it.intent.serverId=="cabin" }
        assertEquals("n".repeat(80),cabin.intent.registration!!.token); assertTrue(cabin.acknowledged)
        assertEquals("login-cabin" to "adult",cabin.intent.loginId to cabin.intent.profileId)
        assertFalse(store.entries.single { it.intent.serverId=="server" }.acknowledged)
    }
    @Test fun unreadableRecordsFailARemovalInsteadOfThrowingIntoSignOut()=runTest {
        store.broken=true
        assertEquals("push_persistence_unavailable",assertIs<ApiResult.Error>(registrar().unregisterDevice("server").result).error)
    }
    @Test fun catchingUpATokenNeitherCancelsNorUndoesAServersRemoval()=runTest {
        var current=token
        val r=registrar(object:AndroidPushTokenProvider { override suspend fun token()=current }); r.registerToken(token)
        val home=owner
        for ((server,profile) in listOf("cabin" to "adult","attic" to "guest")) {
            owner=DurableLoginAuthority("login-$server",AuthScopeSnapshot(server,profile,"https://$server.invalid","$profile-pin",identityGeneration=2))
            r.registerToken(token)
        }
        owner=home.copy(scope=home.scope.copy(identityGeneration=3))
        current="n".repeat(80)
        // The attic is removed while the catch-up is busy with the cabin and has yet to reach it.
        var removal: Deferred<ApiResult<Unit>>?=null
        onAvailable={ if(it.serverUrl=="https://cabin.invalid" && removal==null) { removal=async { r.unregisterDevice("attic").result }; yield() } }
        r.registerOtherServersIfBehind()
        assertIs<ApiResult.Success<Unit>>(removal!!.await())
        assertNull(store.entries.single { it.intent.serverId=="attic" }.intent.registration)
        assertEquals(current,store.entries.single { it.intent.serverId=="cabin" }.intent.registration!!.token)
    }
    @Test fun aCatchUpRenewsOnlyTheRegistrationItFoundBehind()=runTest {
        var current=token
        val r=registrar(object:AndroidPushTokenProvider { override suspend fun token()=current }); r.registerToken(token)
        val home=owner.copy(scope=owner.scope.copy(identityGeneration=9))
        for ((server,profile) in listOf("attic" to "guest","cabin" to "adult")) {
            owner=DurableLoginAuthority("login-$server",AuthScopeSnapshot(server,profile,"https://$server.invalid","$profile-pin",identityGeneration=2))
            r.registerToken(token)
        }
        owner=home; current="n".repeat(80)
        // While the catch-up is busy with the attic, the cabin's login switches profile and registers it.
        var switched=false
        onAvailable={ if(it.serverUrl=="https://attic.invalid" && !switched) {
            switched=true
            owner=DurableLoginAuthority("login-cabin",AuthScopeSnapshot("cabin","kids","https://cabin.invalid","kids-pin",identityGeneration=4))
            assertIs<ApiResult.Success<*>>(r.registerToken(token)); owner=home
        } }
        r.registerOtherServersIfBehind()
        assertEquals("kids",store.entries.single { it.intent.serverId=="cabin" }.intent.profileId)
    }
    @Test fun aRestoreUndoesOnlyItsOwnRemovalAndOnlyWhileItsLoginRemains()=runTest {
        val r=registrar(); r.registerToken(token)
        assertIs<ApiResult.Success<*>>(r.restoreRegistration(r.unregisterDevice("server")))
        val restored=store.entries.single()
        assertEquals(token,restored.intent.registration?.token); assertEquals("login",restored.intent.loginId)
        assertTrue(restored.acknowledged); assertFalse(restored.ownerLeaving)

        // A later removal (another sign-out, the server's removal) stands.
        val earlier=r.unregisterDevice("server"); r.registerToken(token); r.unregisterDevice("server")
        assertIs<ApiResult.Error>(r.restoreRegistration(earlier)); assertNull(store.entries.single().intent.registration)

        r.registerToken(token); val removal=r.unregisterDevice("server")
        savedLogins.remove("server") // the sign-out went through after all
        assertIs<ApiResult.Error>(r.restoreRegistration(removal)); assertNull(store.entries.single().intent.registration)
    }
    @Test fun aRemovalTheSessionCouldNotSendIsRetiredAfterARestartAtTheSameKeyAndGeneration()=runTest {
        registrar().registerToken(token)
        // A server without the retirement route, whose session removal gets no answer.
        uncertain=true
        assertFalse(registrar().unregisterDevice("server").result is ApiResult.Success)
        assertEquals(listOf(1L,2L),generations)
        savedLogins.remove("server") // the sign-out goes ahead and clears the login
        // After a restart, the updated server answers.
        uncertain=false; retireStatus=200
        registrar().retryPendingRetirements()
        assertEquals(listOf(2L,2L),retirements.map { it.third }); assertEquals(setOf(proof),retirements.map { it.second }.toSet())
        assertEquals(listOf(1L,2L),generations)
        val record=store.entries.single(); assertTrue(record.acknowledged); assertNull(record.retirement)
        registrar().retryPendingRetirements(); assertEquals(2,retirements.size)
    }
    @Test fun aRemovalThatRanOutOfTimeWaitingOnARegistrationIsRetiredOnceTheLoginIsGone()=runTest {
        val r=registrar(); r.registerToken(token)
        // A registration holds the server's lock past the removal's budget.
        val gate=CompletableDeferred<Unit>(); onAvailable={ gate.await() }
        val registering=launch { r.registerToken(token) }; runCurrent()
        assertFalse(r.unregisterDevice("server").result is ApiResult.Success)
        assertNull(store.entries.single().retirement)
        savedLogins.remove("server") // the sign-out goes ahead and clears the login
        onAvailable={}; gate.complete(Unit); registering.join()
        retireStatus=200
        registrar().retryPendingRetirements()
        assertEquals(listOf(Triple("https://example.invalid",proof,2L)),retirements)
        val record=store.entries.single(); assertNull(record.intent.registration); assertTrue(record.acknowledged); assertNull(record.retirement)
    }
    @Test fun onlyAFinalAnswerDropsAQueuedRetirement()=runTest {
        val day=24*60*60*1000L
        // status to whether the entry is queued 31 days ago, and whether it is then dropped.
        val cases=listOf(Triple(200,false,true),Triple(403,false,true),Triple(409,false,true),Triple(503,false,false),
            Triple(null,false,false),Triple(404,false,false),Triple(404,true,true))
        for ((status,aged,dropped) in cases) {
            store.entries=emptyList(); savedLogins["server"]="login"
            retireStatus=503; registrar().registerToken(token)
            uncertain=true; registrar().unregisterDevice("server"); uncertain=false // the session removal gets no answer either
            savedLogins.remove("server")
            if (aged) store.entries=store.entries.map { it.copy(retirement=it.retirement!!.copy(queuedAtMs=it.retirement!!.queuedAtMs-31*day)) }
            retireStatus=status; val sent=retirements.size
            registrar().retryPendingRetirements()
            assertEquals(sent+1,retirements.size,"$status")
            val record=store.entries.single()
            assertEquals(dropped,record.retirement==null,"$status aged=$aged")
            assertEquals(status==200,record.acknowledged,"$status")
            assertNull(record.intent.registration)
        }
    }
    @Test fun signingInAgainOrARestoreDropsTheRetirementAndRegistersAboveIt()=runTest {
        val r=registrar(); r.registerToken(token)
        retireStatus=null; uncertain=true // neither the retirement nor the session removal is answered
        assertFalse(r.unregisterDevice("server").result is ApiResult.Success)
        uncertain=false
        assertEquals(2L,store.entries.single().retirement?.generation)
        owner=owner.copy(loginId="next",scope=owner.scope.copy(identityGeneration=2)); savedLogins["server"]="next"
        assertIs<ApiResult.Success<*>>(r.registerToken(token))
        assertEquals(listOf(1L,2L,3L),generations)
        assertNull(store.entries.single().retirement)
        registrar().retryPendingRetirements(); assertEquals(1,retirements.size)

        // A sign-out that stops undoes its removal, retirement included.
        uncertain=true; val removal=r.unregisterDevice("server"); uncertain=false
        assertEquals(4L,store.entries.single().retirement?.generation)
        assertIs<ApiResult.Success<*>>(r.restoreRegistration(removal))
        assertEquals(listOf(1L,2L,3L,4L,5L),generations)
        val record=store.entries.single(); assertNull(record.retirement); assertTrue(record.acknowledged)
        registrar().retryPendingRetirements(); assertEquals(2,retirements.size)
    }
    @Test fun aSlowRetirementLeavesTheSessionRemovalTimeBeforeTheLoginIsCleared()=runTest {
        val r=registrar(); r.registerToken(token)
        // A server without the route that takes 7 seconds to say so, and a session removal that takes 1.5.
        onRetire={ delay(7_000) }; send={ delay(1_500) }
        assertIs<ApiResult.Success<Unit>>(r.unregisterDevice("server").result)
        assertEquals(listOf(1L,2L),generations)
        val record=store.entries.single(); assertTrue(record.acknowledged); assertNull(record.retirement)
    }
    @Test fun conflictStaysDurableAndNeverRotatesProofOrGeneration()=runTest {
        failCode=409; registrar().registerToken(token)
        failCode=null
        assertIs<ApiResult.Error>(registrar().registerToken(token))
        assertIs<ApiResult.Error>(registrar().registerToken("n".repeat(80)))
        assertEquals(listOf(1L),generations); assertEquals(1,store.entries.single().generation)
    }
    @Test fun aSecondAddressOfOneServerDoesNotTakeTheInstallationFromTheFirst()=runTest {
        deployments+=mapOf("server" to "deployment","cabin" to "deployment")
        val server=owner
        val cabin=DurableLoginAuthority("login-cabin",AuthScopeSnapshot.savedLogin("cabin","https://cabin.invalid","cabin-profile","cabin-pin",5))
        // An unrelated server that never answered its registration, nor which deployment it is.
        owner=DurableLoginAuthority("login-attic",AuthScopeSnapshot.savedLogin("attic","https://attic.invalid","attic-profile","attic-pin",5))
        unanswered+="attic"; uncertain=true; registrar().registerToken(token); uncertain=false
        receiptServerId="deployment"; owner=cabin; registrar().registerToken(token)
        owner=server; failCode=403; failError="push_installation_key_mismatch"
        assertIs<ApiResult.Error>(registrar().registerToken(token))
        assertTrue(resets.isEmpty())
        store.entries=store.entries.filterNot { it.intent.serverId=="attic" }
        // Nothing more is sent while the other address holds it, here or in the background.
        val sent=generations.size; clockMs+=7*24*60*60*1000L
        registrar().registerToken(token); owner=cabin; capabilityChecks=0
        repeat(3) { registrar().registerOtherServersIfBehind() }
        assertEquals(sent,generations.size); assertEquals(1,capabilityChecks)
        // Once that address is signed out, this one recovers.
        savedLogins.remove("cabin"); owner=server; failCode=null
        assertIs<ApiResult.Success<*>>(registrar().registerToken(token))
    }
    @Test fun replacementDuringStoreReadOrWriteCannotSend()=runTest {
        store.onRead={owner=owner.copy(scope=owner.scope.copy(identityGeneration=2))}
        assertIs<ApiResult.Error>(registrar().registerToken(token)); assertTrue(generations.isEmpty())
        store.onRead={}; store.onWrite={owner=owner.copy(scope=owner.scope.copy(identityGeneration=3))}
        assertIs<ApiResult.Error>(registrar().registerToken(token)); assertTrue(generations.isEmpty())
        assertFalse(store.entries.single().acknowledged)
    }
    @Test fun lateReplyCannotAcknowledgeReplacementOwner()=runTest {
        send={owner=owner.copy(loginId="replacement",scope=owner.scope.copy(identityGeneration=2))}
        assertIs<ApiResult.Error>(registrar().registerToken(token)); assertFalse(store.entries.single().acknowledged)
    }
    @Test fun delayedTokenLookupCannotOverwriteNewerCallback()=runTest {
        val entered=CompletableDeferred<Unit>(); val oldToken=CompletableDeferred<String>()
        val r=registrar(object:AndroidPushTokenProvider { override suspend fun token():String {
            entered.complete(Unit); return oldToken.await()
        } })
        val delayed=async { r.registerIfAvailable() }
        entered.await()
        assertIs<ApiResult.Success<*>>(r.registerToken("n".repeat(80)))
        oldToken.complete(token)
        assertIs<ApiResult.Error>(delayed.await())
        assertEquals(listOf(1L),generations)
        assertEquals("n".repeat(80),store.entries.single().intent.registration!!.token)
    }

    @Test fun tokenRotationReconcilesExactUncertainIntentBeforeAllocatingNext()=runTest {
        uncertain=true; val r=registrar(); r.registerToken(token)
        uncertain=false
        assertIs<ApiResult.Success<*>>(r.registerToken("n".repeat(80)))
        assertEquals(listOf(1L,1L,2L),generations)
        assertEquals("n".repeat(80),store.entries.single().intent.registration!!.token)
        assertTrue(store.entries.single().acknowledged)
    }

}
