package org.siloserver.silo.common.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue

/**
 * Whether detail surfaces should show advisory age badges (`catalog.show_advisory_age`).
 * Defaults to false outside a [ProvideAdvisoryAge] scope.
 */
val LocalShowAdvisoryAge: ProvidableCompositionLocal<Boolean> =
    compositionLocalOf { false }

/**
 * Hydrates [store] for [sessionKey] (active profile id) and publishes its
 * effective toggle via [LocalShowAdvisoryAge].
 */
@Composable
fun ProvideAdvisoryAge(
    store: AdvisoryAgeStore,
    sessionKey: Any? = null,
    content: @Composable () -> Unit,
) {
    LaunchedEffect(store, sessionKey) {
        if (sessionKey != null) store.hydrateIfNeeded()
    }
    val state by store.state.collectAsState()
    CompositionLocalProvider(
        LocalShowAdvisoryAge provides state.effectiveShowAdvisoryAge,
        content = content,
    )
}
