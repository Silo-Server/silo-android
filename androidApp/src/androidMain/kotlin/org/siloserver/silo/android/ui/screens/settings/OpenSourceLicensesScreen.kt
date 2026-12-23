package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.navigation.rememberDetailListState
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.android.ui.theme.SettingsTextStyles
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.rememberOpenSourceLicenseBlocks
import org.siloserver.silo.common.ui.settings.theatreGlassCanvas

@Composable
fun OpenSourceLicensesScreen(onBackClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .theatreGlassCanvas(),
    ) {
        Scaffold(
            topBar = {
                SiloTopBar(
                    title = stringResource(CommonR.string.settings_about_openSourceLicenses),
                    onBackClick = onBackClick,
                    containerColor = Color.Transparent,
                    centerTitle = true,
                )
            },
            containerColor = Color.Transparent,
        ) { padding ->
            OpenSourceLicenseTexts(
                state = rememberDetailListState(),
                modifier = Modifier.padding(padding),
            )
        }
    }
}

/** The license texts as one selectable document. */
@Composable
internal fun OpenSourceLicenseTexts(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
) {
    val blocks = rememberOpenSourceLicenseBlocks(linesPerBlock = 32)
    SelectionContainer(modifier = modifier) {
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = SettingsDimens.pageGutter,
                end = SettingsDimens.pageGutter,
                top = SettingsDimens.pageTopPadding,
                bottom = SettingsDimens.pageBottomSpacer,
            ),
        ) {
            items(blocks.size) { index ->
                val block = blocks[index]
                Text(
                    text = block.text,
                    style = SettingsTextStyles.rowDescription.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        // Full first and last lines, so the blocks read as one text.
                        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
                        textDirection = TextDirection.Ltr,
                    ),
                    color = TheatreGlassColors.PrimaryText,
                    modifier = Modifier.padding(top = if (block.startsLicense && index > 0) 32.dp else 0.dp),
                )
            }
        }
    }
}
