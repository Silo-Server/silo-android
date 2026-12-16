package org.siloserver.silo.common.sync

import org.siloserver.silo.model.server.ServerEntry

class SyncLoginReview internal constructor(val address: String, val target: EnrollmentLogin)

/** Refresh savedLogins and check the list even when this address has no verified ID yet. */
suspend fun PhoneSync.reviewNewLogin(server: ServerEntry, userId: String, localId: String): SyncLoginReview? = run { local ->
    if (tokens.hasTemporaryScope()) return@run null
    val address = server.url.savedSyncAddress()
    val listed = local.book().objects("servers").any { member ->
        member.account(userId) != null && (member.str("server_id") == server.verifiedServerId ||
            member.rows("addresses").any { it.str("url") == address })
    }
    if (listed) return@run null
    val target = enrollmentLogin()
    if (target.server != server.id || target.user != userId || target.account != localId ||
        target.verifiedServer != server.verifiedServerId) return@run null
    SyncLoginReview(address, target)
}
