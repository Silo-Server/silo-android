package org.siloserver.silo.tv.ui.screens.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import org.siloserver.silo.common.emby.EmbyClient
import org.siloserver.silo.common.plus.PlusOtherServers
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButton
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButtonKind

/**
 * Silo+ on TV sign-in: Emby, Jellyfin and Plex buttons, for using the app
 * without a Silo server. Each opens that server, or its sign-in.
 */
@Composable
internal fun TvPlusOtherServers(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // Re-reads sign-in state after signing in or out on a server's screen.
    @Suppress("UNUSED_VARIABLE") val changes = EmbyClient.changes.intValue
    @Suppress("UNUSED_VARIABLE") val vpnChanges = org.siloserver.silo.common.vpn.SiloVpn.changes.intValue
    val signedIn = EmbyClient.KINDS.filter { EmbyClient.account(context, it) != null }
    Column(modifier) {
        Text(
            PlusOtherServers.HEADING,
            color = MarqueeColors.InkSecondary,
            fontSize = 15.sp,
        )
        Text(
            if (signedIn.isEmpty()) {
                PlusOtherServers.BODY
            } else {
                "Signed in to ${signedIn.joinToString(" and ") { EmbyClient.label(it) }}. Pick one to open it."
            },
            color = MarqueeColors.InkTertiary,
            fontSize = 14.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(420.dp).padding(top = 3.dp),
        )
        Row(Modifier.padding(top = 9.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            EmbyClient.KINDS.forEach { kind ->
                TvMarqueeButton(
                    onClick = { PlusOtherServers.open(context, kind) },
                    kind = TvMarqueeButtonKind.Glass,
                    compact = true,
                ) { ink ->
                    PlusOtherServers.Badge(kind, 18.dp)
                    Text(
                        if (kind in signedIn) EmbyClient.label(kind) else "${EmbyClient.label(kind)} sign in",
                        color = ink,
                        maxLines = 1,
                    )
                }
            }
            // Silo+ VPN: sign in to the VPN before (or without) Silo.
            TvMarqueeButton(
                onClick = { org.siloserver.silo.common.vpn.VpnActivity.start(context) },
                kind = TvMarqueeButtonKind.Glass,
                compact = true,
            ) { ink ->
                PlusOtherServers.VpnBadge(18.dp)
                Text(
                    if (org.siloserver.silo.common.vpn.SiloVpn.phase == org.siloserver.silo.common.vpn.SiloVpn.Phase.CONNECTED) "VPN on" else "VPN",
                    color = ink,
                    maxLines = 1,
                )
            }
        }
    }
}
