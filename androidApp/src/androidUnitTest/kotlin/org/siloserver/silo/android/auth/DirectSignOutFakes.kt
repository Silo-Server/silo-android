package org.siloserver.silo.android.auth

import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import org.siloserver.silo.common.direct.CapabilityAnswer
import org.siloserver.silo.common.direct.DirectAccount
import org.siloserver.silo.common.direct.DirectClient
import org.siloserver.silo.common.direct.DirectServer
import org.siloserver.silo.common.direct.EnrollAnswer
import org.siloserver.silo.common.direct.IdentityAnswer
import org.siloserver.silo.common.direct.SiloDirectCoordinator
import org.siloserver.silo.common.direct.WithdrawAnswer

/**
 * A Silo Direct coordinator with one client for [account], recording the
 * withdrawal and the close into [events]. Proxies, so this app's tests need
 * none of the bundle's own types.
 */
internal fun TestScope.directWithClient(
    account: DirectAccount,
    events: MutableList<String>,
    onWithdraw: () -> Unit = {},
): SiloDirectCoordinator {
    val server = fake<DirectServer> { name ->
        when (name) {
            "capability" -> CapabilityAnswer.Document("""{"state":"available","allowed":true}""")
            "enroll" -> EnrollAnswer.NoResponse
            "withdraw" -> { events += "withdraw"; onWithdraw(); WithdrawAnswer.DONE }
            "identify" -> IdentityAnswer.UNKNOWN
            "isOwnLogin" -> true
            "hasReplacementLogin" -> false
            else -> Unit
        }
    }
    val client = fake<DirectClient> { name ->
        when (name) {
            "getStatuses" -> emptyFlow<Any>()
            "close" -> { events += "close"; Unit }
            else -> Unit
        }
    }
    return SiloDirectCoordinator(backgroundScope, { client }, server, log = {}).also { it.update(account) }
}

/** Every call answers at once, so a suspend function returns without suspending. */
private inline fun <reified T> fake(crossinline answer: (String) -> Any): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T
