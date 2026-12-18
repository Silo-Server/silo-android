package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.screens.profiles.ProfileAvatar
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.android.ui.theme.SettingsTextStyles
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.ui.components.avatarRef
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.profileAmbientAccentColor
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.model.auth.User
import org.siloserver.silo.model.profile.Profile

/**
 * The account card at the top of Settings (Apple `SettingsAccountCard`): the
 * active profile's avatar and name, the account and server underneath, an
 * "Admin" capsule for administrators, and a chevron. Tapping it switches
 * profile.
 *
 * Sign Out sits at the foot of the overview and Pair Device under Connection,
 * as on the Apple apps. Session management and the admin surface stay absent:
 * both were removed from the Android clients outright.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAccountCard(
    profile: Profile?,
    user: User?,
    serverHost: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val name = profile?.name?.takeIf { it.isNotBlank() }
        ?: user?.username?.takeIf { it.isNotBlank() }
        ?: stringResource(CommonR.string.settings_profile)
    val username = user?.username?.takeIf { it.isNotBlank() }
    val subtitle = when {
        username != null && username != name && serverHost != null ->
            stringResourceWithNames(CommonR.string.settings_account_userAtServer, username, serverHost)
        serverHost != null -> serverHost
        username != null && username != name -> username
        else -> stringResource(CommonR.string.settings_account_tapToSwitch)
    }
    val isAdministrator = user?.role.equals("admin", ignoreCase = true)
    val switchLabel = stringResource(CommonR.string.settings_account_switchProfile)

    val colors = MaterialTheme.colorScheme
    val accent = profileAmbientAccentColor(profile)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(SettingsGroupShape)
            .background(TheatreGlassColors.Glass)
            .background(Brush.horizontalGradient(listOf(MarqueeColors.BrandBlue.copy(alpha = 0.14f), Color.Transparent)))
            .border(1.dp, TheatreGlassColors.GlassBorder, SettingsGroupShape)
            .clickable(role = Role.Button, onClickLabel = switchLabel, onClick = onClick)
            .padding(SettingsDimens.rowHorizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (profile != null) {
            ProfileAvatar(
                avatar = profile.avatarRef(),
                name = profile.name,
                size = SettingsDimens.avatarSize,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(SettingsDimens.avatarSize)
                    .clip(CircleShape)
                    .background(colors.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(SettingsDimens.avatarSize / 2),
                )
            }
        }

        Spacer(modifier = Modifier.width(SettingsDimens.avatarGap))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(SettingsDimens.rowLabelGap),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(SettingsDimens.rowTrailingGap),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = name,
                    style = SettingsTextStyles.accountName,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isAdministrator) {
                    Text(
                        text = stringResource(CommonR.string.settings_account_admin),
                        style = SettingsTextStyles.badge,
                        color = accent,
                        modifier = Modifier
                            .background(accent.copy(alpha = 0.12f), CircleShape)
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.width(SettingsDimens.rowTrailingGap))
        SettingsRowChevron()
    }
}
