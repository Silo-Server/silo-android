package org.siloserver.silo.common.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import org.siloserver.silo.common.R
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.settings.PlaybackSettingsKeys

/** Extra buffer for live channels as this device resolves it. 0 is automatic. */
data class LiveBuffer(
    val seconds: Int,
    /** This device holds its own value. */
    val own: Boolean,
    /** What the administrator chose for everyone. */
    val serverDefault: Int,
)

/** Null where the active profile has no live channels, or its server no such setting. */
fun PlayerSettingsStore.liveBufferFlow(liveTv: LiveTvStore): Flow<LiveBuffer?> =
    combine(liveBufferSecondsFlow, deviceOverrideKeysFlow, liveTv.liveBufferDefault) { seconds, overrides, default ->
        default?.let { LiveBuffer(seconds ?: it, PlaybackSettingsKeys.LiveBufferSeconds in overrides, it) }
    }

@Composable
private fun liveBufferLabel(seconds: Int): String =
    if (seconds <= 0) stringResource(R.string.settings_liveBuffer_automatic)
    else pluralStringResource(R.plurals.settings_liveBuffer_extra, seconds, seconds)

/**
 * The server's default applies here. Without a value of its own this device takes the profile's first, and while it
 * has one, nothing says whether the profile does too.
 */
internal val LiveBuffer.followsServer: Boolean get() = !own && seconds == serverDefault

/** What this device goes by without a value of its own. It names the server's default only where that is what applies. */
@Composable
private fun LiveBuffer.inheritedLabel(): String =
    if (followsServer) stringResource(R.string.settings_liveBuffer_serverDefault, liveBufferLabel(serverDefault))
    else UseProfileSettingsCopy.option

/** The row's value: a server default says that it is one. */
@Composable
fun LiveBuffer.label(): String = if (followsServer) inheritedLabel() else liveBufferLabel(seconds)

/** What the live buffer can be set to, with null for no value of this device's own. One set elsewhere stays in the list. */
@Composable
fun LiveBuffer.choices(): List<Pair<Int?, String>> =
    listOf(null to inheritedLabel()) +
        (listOf(0, 5, 10) + listOfNotNull(seconds.takeIf { own })).distinct().sorted().map { it to liveBufferLabel(it) }
