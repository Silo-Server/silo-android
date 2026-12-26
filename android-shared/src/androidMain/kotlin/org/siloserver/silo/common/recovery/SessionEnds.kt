package org.siloserver.silo.common.recovery

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onSubscription
import org.siloserver.silo.network.TokenManager

/**
 * [TokenManager.sessionExpired] for the screens of a launch. That event is
 * never repeated, and a session can end while the launch is still choosing a
 * screen, before anything listens. [startedSignedIn]: the launch found a
 * session, so if it is gone by now, it ended in between.
 */
fun TokenManager.sessionEnds(startedSignedIn: Boolean): Flow<Unit> = sessionExpired.onSubscription {
    if (startedSignedIn && getAccessToken().isNullOrBlank()) emit(Unit)
}
