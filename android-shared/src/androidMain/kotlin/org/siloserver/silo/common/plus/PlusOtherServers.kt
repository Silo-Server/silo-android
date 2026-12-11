package org.siloserver.silo.common.plus

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.emby.EmbyClient
import org.siloserver.silo.common.emby.MediaServersActivity
import org.siloserver.silo.common.ui.marquee.MarqueeColors

/**
 * Silo+ without a Silo server: the sign-in pages offer Emby, Jellyfin and
 * Plex too, so the app is usable with only one of those. Their screens
 * ([org.siloserver.silo.common.emby.EmbyActivity]) need no Silo session.
 */
object PlusOtherServers {

    private const val PREFS = "silo_plus_standalone"
    private const val KEY_LAST = "last_kind"

    /** Opened once per launch at most, so Back from the server returns to sign-in. */
    @Volatile private var autoOpened = false

    const val HEADING = "No Silo server?"
    const val BODY = "Use Silo+ with your Emby, Jellyfin or Plex server instead."

    /** Remembered by the server screen, so the next launch opens the same one. */
    fun rememberKind(context: Context, kind: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LAST, kind).apply()
    }

    /** The signed-in server to open when there is no Silo server: the last used, else the first. */
    fun preferredKind(context: Context): String? {
        val signedIn = EmbyClient.KINDS.filter { EmbyClient.account(context, it) != null }
        if (signedIn.isEmpty()) return null
        val last = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, null)
        return last?.takeIf { it in signedIn } ?: signedIn.first()
    }

    /** Opens [kind]: its library when signed in, otherwise its sign-in. */
    fun open(context: Context, kind: String) {
        rememberKind(context, kind)
        MediaServersActivity.open(context, kind)
    }

    /** "Signed in as alex on Living room", or how to sign in. */
    fun status(context: Context, kind: String): String =
        if (EmbyClient.account(context, kind) == null) {
            if (kind == EmbyClient.PLEX) "Sign in with your Plex account or a link code" else "Sign in with your server address"
        } else {
            MediaServersActivity.status(context, kind)
        }

    /**
     * With no Silo server on this device but a media server signed in, opens
     * that server straight away (once per launch).
     */
    @Composable
    fun AutoOpenWithoutSilo(hasSiloServer: Boolean) {
        val context = LocalContext.current
        LaunchedEffect(hasSiloServer) {
            if (hasSiloServer || autoOpened) return@LaunchedEffect
            val kind = preferredKind(context) ?: return@LaunchedEffect
            autoOpened = true
            MediaServersActivity.open(context, kind)
        }
    }

    /** Each service's colours, matching [org.siloserver.silo.common.emby.MediaServerBadge]. */
    fun badgeColours(kind: String): Pair<Color, Color> = when (kind) {
        EmbyClient.JELLYFIN -> Color(0xFF7B5CD6) to Color(0xFF1FA2E0)
        EmbyClient.PLEX -> Color(0xFFE5A00D) to Color(0xFFCC8A00)
        else -> Color(0xFF4CAF50) to Color(0xFF2E8B3A)
    }

    /** The service's rounded-square badge with its initial. */
    @Composable
    fun Badge(kind: String, size: Dp) {
        val (a, b) = badgeColours(kind)
        Box(
            Modifier
                .size(size)
                .clip(RoundedCornerShape(size * 0.26f))
                .background(Brush.linearGradient(listOf(a, b))),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                EmbyClient.label(kind).take(1),
                style = TextStyle(
                    color = if (kind == EmbyClient.PLEX) Color(0xFF1B1B1B) else Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = (size.value * 0.5f).sp,
                ),
            )
        }
    }

    /** The phone's section: a heading and one row each for Emby, Jellyfin and Plex. */
    @Composable
    fun PhoneSection(modifier: Modifier = Modifier) {
        val context = LocalContext.current
        // Re-reads sign-in state after signing in or out on a server's screen.
        @Suppress("UNUSED_VARIABLE") val changes = EmbyClient.changes.intValue
        Column(modifier.fillMaxWidth()) {
            BasicText(
                HEADING,
                style = TextStyle(color = MarqueeColors.InkSecondary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                modifier = Modifier.padding(start = 2.dp),
            )
            BasicText(
                BODY,
                style = TextStyle(color = MarqueeColors.InkTertiary, fontSize = 13.sp),
                modifier = Modifier.padding(start = 2.dp, top = 2.dp, bottom = 10.dp),
            )
            val shape = RoundedCornerShape(16.dp)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(Color.White.copy(alpha = 0.07f))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), shape),
            ) {
                EmbyClient.KINDS.forEachIndexed { index, kind ->
                    if (index > 0) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 66.dp)
                                .height(1.dp)
                                .background(Color.White.copy(alpha = 0.10f)),
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { open(context, kind) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Badge(kind, 40.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            BasicText(
                                EmbyClient.label(kind),
                                style = TextStyle(color = MarqueeColors.Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                                maxLines = 1,
                            )
                            BasicText(
                                status(context, kind),
                                style = TextStyle(color = MarqueeColors.InkTertiary, fontSize = 13.sp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Image(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            colorFilter = ColorFilter.tint(MarqueeColors.InkTertiary),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            VpnRow(Modifier.padding(top = 12.dp))
        }
    }

    /** Silo+ VPN on the phone's sign-in pages: sign in to the VPN before (or without) Silo. */
    @Composable
    fun VpnRow(modifier: Modifier = Modifier) {
        val context = LocalContext.current
        val changes = org.siloserver.silo.common.vpn.SiloVpn.changes.intValue
        val line = androidx.compose.runtime.remember(changes) { org.siloserver.silo.common.vpn.SiloVpn.statusLine(context) }
        val shape = RoundedCornerShape(16.dp)
        Row(
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Color.White.copy(alpha = 0.07f))
                .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
                .clickable(role = Role.Button) { org.siloserver.silo.common.vpn.VpnActivity.start(context) }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VpnBadge(40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    "VPN",
                    style = TextStyle(color = MarqueeColors.Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
                BasicText(
                    line,
                    style = TextStyle(color = MarqueeColors.InkTertiary, fontSize = 13.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Image(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                colorFilter = ColorFilter.tint(MarqueeColors.InkTertiary),
                modifier = Modifier.size(18.dp),
            )
        }
    }

    /** The VPN's rounded-square badge, in the style of [Badge]. */
    @Composable
    fun VpnBadge(size: Dp) {
        Box(
            Modifier
                .size(size)
                .clip(RoundedCornerShape(size * 0.26f))
                .background(Brush.linearGradient(listOf(Color(0xFF2F6FEB), Color(0xFF1B3F99)))),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                androidx.compose.material.icons.Icons.Filled.VpnKey,
                contentDescription = null,
                colorFilter = ColorFilter.tint(Color.White),
                modifier = Modifier.size(size * 0.55f),
            )
        }
    }
}
