package org.siloserver.silo.android.ui.screens.profiles

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.screens.auth.AuthColors
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.ProfileAvatarRef
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.components.isEmojiAvatar
import org.siloserver.silo.common.ui.components.profileAvatarDisplayText
import org.siloserver.silo.common.ui.components.rememberFarmAvatars
import org.siloserver.silo.common.ui.components.rememberProfileAvatarImage

/**
 * Displays a profile avatar as an image, emoji, or initials inside a coloured circle.
 *
 * @param avatar Avatar ref + server-resolved URL for the profile.
 * @param name Profile name, used for initials fallback.
 * @param size Circle diameter.
 * @param selected Whether to show a highlight border.
 * @param onClick Optional click handler.
 * @param contentDescription What a screen reader reads for an avatar image: by default "<name> avatar".
 */
@Composable
fun ProfileAvatar(
    avatar: ProfileAvatarRef,
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 72.dp,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    contentDescription: String = stringResourceWithNames(CommonR.string.profiles_avatar_description, name),
) {
    val displayText = profileAvatarDisplayText(avatar = avatar, name = name)
    // iOS ProfileAvatarView uses a single flat siloSurfaceVariant (#0E0F12).
    val bgColor = Color(0xFF0E0F12)
    val avatarImage = rememberProfileAvatarImage(avatar)

    val borderModifier = if (selected) {
        Modifier.border(3.dp, AuthColors.Primary, CircleShape)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .size(size)
            .then(borderModifier)
            .clip(CircleShape)
            .background(bgColor)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (avatarImage != null) {
            ThumbhashImage(
                url = avatarImage.url,
                thumbhash = null,
                contentDescription = contentDescription,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape),
                contentScale = ContentScale.Crop,
                transparent = true,
                cacheKey = avatarImage.cacheKey,
                onError = avatarImage.onLoadFailed,
            )
        } else {
            // iOS: emoji at size*0.45; initials at size*0.34 semibold, onSurface.
            if (isEmojiAvatar(avatar)) {
                Text(
                    text = displayText,
                    fontSize = (size.value * 0.45).sp,
                )
            } else {
                Text(
                    text = displayText,
                    fontSize = (size.value * 0.34).sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AuthColors.OnSurface,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FarmAvatarPicker(selectedAvatar: String?, onSelect: (String) -> Unit) {
    val avatars = rememberFarmAvatars() ?: return
    var category by remember(avatars) { mutableStateOf(avatars.categoryFor(selectedAvatar)) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        avatars.categories.forEach { option ->
            FilterChip(
                selected = option == category,
                onClick = { category = option },
                label = { Text(option.label.text()) },
            )
        }
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        category.presets.forEach { preset ->
            val label = preset.label.text()
            ProfileAvatar(
                avatar = ProfileAvatarRef(preset.ref),
                name = label,
                contentDescription = label,
                size = 48.dp,
                selected = selectedAvatar == preset.ref,
                onClick = { onSelect(if (selectedAvatar == preset.ref) "" else preset.ref) },
            )
        }
    }
}
