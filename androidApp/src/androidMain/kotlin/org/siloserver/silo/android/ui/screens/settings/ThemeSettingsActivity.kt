package org.siloserver.silo.android.ui.screens.settings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.plus.SiloPlusThemes
import org.siloserver.silo.common.plus.SiloPlusLogo
import org.siloserver.silo.common.plus.SiloPlusLogoImage
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.theme.SiloTheme

/**
 * Silo+ (phone only): pick a colour theme and edit custom CSS. A theme
 * recolours the whole app at once; CSS colour variables override it, and the
 * stylesheet is also added to plugin pages.
 */
class ThemeSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SiloTheme {
                ThemeSettingsScreen(onBack = { finish() })
            }
        }
    }

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, ThemeSettingsActivity::class.java))
        }
    }
}

private const val CSS_EXAMPLE = """/* Colours for the Silo+ app */
:root {
  --page: #0b0a1e;
  --card: #1b1840;
  --accent: #b7a4ff;
  --text: #f1efff;
}

/* Anything else styles plugin pages (Live TV, Apps) */
.chan { border-radius: 18px; }
"""

@Composable
private fun FontRow(name: String, description: String, family: FontFamily, selected: Boolean, onClick: () -> Unit) {
    val p = SiloPlusThemes.p
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) p.primary.copy(alpha = 0.16f) else p.surfaceElevated)
            .border(1.dp, if (selected) p.primary else p.border, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, color = p.text, fontFamily = family, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            Text("Aa Bb 123 · $description", color = p.secondaryText, fontFamily = family, fontSize = 13.sp)
        }
        if (selected) Icon(Icons.Filled.Check, contentDescription = "Selected", tint = p.primary)
    }
}

@Composable
private fun MenuOption(name: String, description: String, selected: Boolean, onClick: () -> Unit) {
    val p = SiloPlusThemes.p
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) p.primary.copy(alpha = 0.16f) else p.surfaceElevated)
            .border(1.dp, if (selected) p.primary else p.border, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, color = p.text, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            Text(description, color = p.secondaryText, fontSize = 13.sp)
        }
        if (selected) Icon(Icons.Filled.Check, contentDescription = "Selected", tint = p.primary)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThemeSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val p = SiloPlusThemes.p
    var css by remember { mutableStateOf(SiloPlusThemes.customCss) }
    val saved = css == SiloPlusThemes.customCss

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(p.page)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = p.text)
            }
            Text("Themes, fonts & CSS", color = p.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            SectionTitle("Menu", p.secondaryText)
            MenuOption(
                name = "Bottom bar",
                description = "Home, Libraries, Live TV, Servers and Games along the bottom",
                selected = SiloPlusThemes.phoneMenu != "side",
                onClick = { SiloPlusThemes.setPhoneMenu(context, "bottom") },
            )
            MenuOption(
                name = "Side bar",
                description = "Every section down the left, including For You, Calendar and Downloads",
                selected = SiloPlusThemes.phoneMenu == "side",
                onClick = { SiloPlusThemes.setPhoneMenu(context, "side") },
            )

            Spacer(Modifier.height(28.dp))
            SectionTitle("Theme", p.secondaryText)
            Text(
                "Recolours the whole app: Home, Movies, Libraries, Settings and the rest.",
                color = p.secondaryText,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(12.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                SiloPlusThemes.all.forEach { theme ->
                    ThemeCard(
                        theme = theme,
                        selected = theme.id == SiloPlusThemes.themeId,
                        textColor = p.text,
                        onClick = { SiloPlusThemes.select(context, theme.id) },
                    )
                }
            }

            Spacer(Modifier.height(28.dp))
            LogoSection()

            Spacer(Modifier.height(28.dp))
            DecorationsSection()

            Spacer(Modifier.height(28.dp))
            SectionTitle("Font", p.secondaryText)
            Text(
                "Each theme comes with a font. Keep it, or pick your own.",
                color = p.secondaryText,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(10.dp))
            val themeFont = SiloPlusThemes.fonts.firstOrNull { it.id == p.font } ?: SiloPlusThemes.fonts.first()
            FontRow(
                name = "Match the theme",
                description = "Now: ${themeFont.name}",
                family = themeFont.family ?: FontFamily.Default,
                selected = SiloPlusThemes.fontId == SiloPlusThemes.THEME_FONT,
                onClick = { SiloPlusThemes.selectFont(context, SiloPlusThemes.THEME_FONT) },
            )
            SiloPlusThemes.fonts.forEach { f ->
                FontRow(
                    name = f.name,
                    description = f.description,
                    family = f.family ?: FontFamily.Default,
                    selected = SiloPlusThemes.fontId == f.id,
                    onClick = { SiloPlusThemes.selectFont(context, f.id) },
                )
            }

            Spacer(Modifier.height(28.dp))
            SectionTitle("Custom CSS", p.secondaryText)
            Text(
                "Colour variables in :root change the app's colours on top of the theme. " +
                    "Everything in the box is also applied to plugin pages such as Live TV.",
                color = p.secondaryText,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = css,
                onValueChange = { css = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 220.dp),
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = p.text),
                placeholder = { Text(":root { --accent: #ff9ec7; }", fontFamily = FontFamily.Monospace, color = p.muted) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = p.primary,
                    unfocusedBorderColor = p.border,
                    cursorColor = p.primary,
                    focusedContainerColor = p.surfaceElevated,
                    unfocusedContainerColor = p.surfaceElevated,
                ),
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        SiloPlusThemes.saveCss(context, css)
                        Toast.makeText(context, "CSS saved", Toast.LENGTH_SHORT).show()
                    },
                    enabled = !saved,
                    colors = ButtonDefaults.buttonColors(containerColor = p.primary, contentColor = p.onPrimary),
                ) { Text("Save") }
                OutlinedButton(onClick = { css = CSS_EXAMPLE }) { Text("Example", color = p.text) }
                OutlinedButton(
                    onClick = {
                        css = ""
                        SiloPlusThemes.saveCss(context, "")
                    },
                ) { Text("Reset", color = p.text) }
            }

            Spacer(Modifier.height(20.dp))
            SectionTitle("Colour variables", p.secondaryText)
            SiloPlusThemes.variables.forEach { (name, what) ->
                Row(modifier = Modifier.padding(vertical = 3.dp)) {
                    Text(name, color = p.primary, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.width(132.dp))
                    Text(what, color = p.secondaryText, fontSize = 13.sp)
                }
            }
            Text(
                "Colours can be #rgb, #rrggbb, #rrggbbaa, rgb() or rgba(). This is only on the phone app.",
                color = p.muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 10.dp, bottom = 32.dp),
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String, color: Color) {
    Text(
        text.uppercase(),
        color = color,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = 6.dp),
    )
}

@Composable
private fun ThemeCard(theme: SiloPlusThemes.Palette, selected: Boolean, textColor: Color, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .width(104.dp)
            .clip(shape)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
                .clip(shape)
                .background(theme.page)
                .border(if (selected) 3.dp else 1.dp, if (selected) theme.primary else Color.White.copy(alpha = 0.18f), shape),
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(theme.surfaceElevated),
                )
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .width(54.dp)
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(theme.text.copy(alpha = 0.8f)),
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier
                        .width(38.dp)
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(theme.secondaryText),
                )
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier
                        .width(44.dp)
                        .height(16.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(theme.primary),
                )
            }
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(theme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Check, contentDescription = "Selected", tint = theme.onPrimary, modifier = Modifier.size(16.dp))
                }
            }
        }
        Text(theme.name, color = textColor, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
    }
}

/** Silo+: the top-bar logo. Silo's own, a Silo+ logo, or your own picture (from the phone or a link). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogoSection() {
    val context = LocalContext.current
    val p = SiloPlusThemes.p
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var linkOpen by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    fun useLogo(load: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                load()
                Toast.makeText(context, "Logo updated", Toast.LENGTH_SHORT).show()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                Toast.makeText(context, "Couldn't use that picture: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent(),
    ) { uri -> if (uri != null) useLogo { SiloPlusLogo.setCustom(context, uri) } }

    SectionTitle("Logo", p.secondaryText)
    Text("The logo at the top of the app. Pick one, or use your own picture.", color = p.secondaryText, fontSize = 14.sp)
    Spacer(Modifier.height(12.dp))
    val hasCustom = SiloPlusLogo.customVersion >= 0 && SiloPlusLogo.hasCustom(context)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SiloPlusLogo.choices.forEach { choice ->
            if (choice.id == SiloPlusLogo.CUSTOM && !hasCustom) return@forEach
            val selected = SiloPlusLogo.logoId == choice.id
            Column(
                modifier = Modifier
                    .width(104.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) p.primary.copy(alpha = 0.16f) else p.surfaceElevated)
                    .border(if (selected) 2.dp else 1.dp, if (selected) p.primary else p.border, RoundedCornerShape(12.dp))
                    .clickable { SiloPlusLogo.select(context, choice.id) }
                    .padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.height(36.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    SiloPlusLogoImage(
                        silo = androidx.compose.ui.res.painterResource(org.siloserver.silo.android.R.drawable.silo_wordmark),
                        contentDescription = choice.name,
                        show = choice.id,
                        modifier = Modifier.height(30.dp).width(80.dp),
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(choice.name, color = p.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(
            onClick = { picker.launch("image/*") },
            enabled = !busy,
            colors = ButtonDefaults.buttonColors(containerColor = p.primary, contentColor = p.onPrimary),
        ) { Text(if (hasCustom) "Choose another picture" else "Use your own picture") }
        OutlinedButton(onClick = { linkOpen = true }, enabled = !busy) { Text("From a link", color = p.text) }
    }
    Text(
        "PNG with a see-through background looks best. It's kept on this phone.",
        color = p.secondaryText,
        fontSize = 12.sp,
        modifier = Modifier.padding(top = 6.dp),
    )
    if (linkOpen) {
        var link by remember { mutableStateOf("") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { linkOpen = false },
            title = { Text("Logo from a link") },
            text = {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    singleLine = true,
                    placeholder = { Text("https://example.com/logo.png") },
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        linkOpen = false
                        if (link.isNotBlank()) useLogo { SiloPlusLogo.setCustom(context, link) }
                    },
                ) { Text("Use it") }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { linkOpen = false }) { Text("Cancel") } },
        )
    }
}

/** Silo+: seasonal decorations (snow at Christmas and so on), automatic, a chosen one, or off. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DecorationsSection() {
    val context = LocalContext.current
    val p = SiloPlusThemes.p
    org.siloserver.silo.common.plus.SiloPlusSeasons.ensureLoaded(context)
    val seasons = org.siloserver.silo.common.plus.SiloPlusSeasons
    SectionTitle("Seasonal decorations", p.secondaryText)
    Text("Snow at Christmas, confetti at New Year, bats at Halloween… Automatic follows the calendar.", color = p.secondaryText, fontSize = 14.sp)
    Spacer(Modifier.height(12.dp))
    val options = listOf(seasons.AUTO to "Automatic", seasons.OFF to "Off") + org.siloserver.silo.common.plus.SiloPlusSeasons.Season.entries.map { it.id to it.label }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (id, label) ->
            val selected = seasons.mode == id
            Text(
                label,
                color = if (selected) p.onPrimary else p.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) p.primary else p.surfaceElevated)
                    .border(1.dp, if (selected) p.primary else p.border, RoundedCornerShape(50))
                    .clickable { seasons.select(context, id) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
    Text(
        "Now: " + seasons.label(),
        color = p.secondaryText,
        fontSize = 12.sp,
        modifier = Modifier.padding(top = 6.dp),
    )
}
