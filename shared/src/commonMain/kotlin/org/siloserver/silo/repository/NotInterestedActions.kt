package org.siloserver.silo.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.apiv2.MembershipV2Api
import org.siloserver.silo.network.apiv2.captureProfileScope
import org.siloserver.silo.repository.port.MembershipPort

/** A menu belongs to the identity that opened it, even if the profile changes before a tap. */
class NotInterestedActions(
    private val api: MembershipV2Api,
    private val tokens: TokenManager,
    private val identity: IdentityTransitionBarrier,
    private val memberships: MembershipActions,
) {
    val generation = identity.generation
    val actions = memberships.actions
    private val available = MutableStateFlow<Long?>(null)
    val availableGeneration = available.asStateFlow()

    suspend fun checkAvailability(menuGeneration: Long) {
        if (available.value == menuGeneration) return
        // Wait for an in-progress profile switch to finish before taking its snapshot.
        identity.withCurrentGeneration(menuGeneration) { } ?: return
        val owner = tokens.captureProfileScope()?.takeIf { it.identityGeneration == menuGeneration } ?: return
        val result = api.notInterestedAvailable(owner)
        if (result is ApiResult.Success && result.data && generation.value == menuGeneration) {
            available.value = menuGeneration
        }
    }

    suspend fun set(menuGeneration: Long, contentId: String, marked: Boolean) {
        if (available.value != menuGeneration) return
        val intent = identity.withCurrentGeneration(menuGeneration) {
            memberships.begin(contentId, MembershipPort.Kind.NOT_INTERESTED, marked)
        } ?: return
        memberships.perform(intent)
    }
}
