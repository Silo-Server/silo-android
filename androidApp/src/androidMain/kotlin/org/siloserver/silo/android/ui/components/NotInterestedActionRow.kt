package org.siloserver.silo.android.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.catalog.NotInterested
import org.siloserver.silo.repository.MembershipActions
import org.siloserver.silo.repository.NotInterestedActions
import org.siloserver.silo.repository.port.MembershipPort

@Composable
internal fun NotInterestedActionRow(
    contentId: String,
    type: String,
    isNotInterested: Boolean?,
    onDismiss: () -> Unit,
    preloaded: Boolean = false,
) {
    if (isNotInterested == null || !NotInterested.canMark(type) || contentId.isBlank()) return
    val controller: NotInterestedActions = koinInject()
    val menuGeneration = remember(controller, contentId) { controller.generation.value }
    val generation by controller.generation.collectAsState()
    if (menuGeneration != generation) return
    if (preloaded) {
        // Detail checks while the page loads. A late answer belongs to the next opening.
        val availableAtOpen = remember(controller, contentId) { controller.availableGeneration.value }
        if (availableAtOpen != menuGeneration) return
    } else {
        LaunchedEffect(controller, menuGeneration) { controller.checkAvailability(menuGeneration) }
        val availableFor by controller.availableGeneration.collectAsState()
        if (availableFor != menuGeneration) return
    }

    // The screen outlives the popup. MembershipNoticeHost handles unconfirmed writes.
    val scope = LocalLifecycleOwner.current.lifecycleScope
    val actions by controller.actions.collectAsState()
    val key = MembershipActions.Key(contentId, MembershipPort.Kind.NOT_INTERESTED)
    MediaActionRow(
        text = stringResource(
            if (isNotInterested) CommonR.string.cardMenu_showInRecommendations else CommonR.string.cardMenu_notInterested,
        ),
        icon = if (isNotInterested) Icons.Outlined.ThumbUp else Icons.Outlined.ThumbDown,
        enabled = actions[key]?.busy != true,
        onClick = {
            scope.launch { controller.set(menuGeneration, contentId, !isNotInterested) }
            onDismiss()
        },
    )
}
