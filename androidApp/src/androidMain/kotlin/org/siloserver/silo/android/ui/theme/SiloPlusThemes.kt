package org.siloserver.silo.android.ui.theme

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

/**
 * Silo+ (phone only): colour themes and custom CSS.
 *
 * The phone app is native, not a web page, so CSS can't restyle it directly.
 * Instead a theme is a [Palette] that backs the app's colour constants
 * (Color.kt) and Material colour scheme, so every screen follows it. Custom
 * CSS works two ways: colour variables in it (`--background`, `--accent`,
 * ...) override the theme's colours in the app, and the whole stylesheet is
 * added to plugin pages (Apps, Live TV) along with the theme's colours.
 *
 * Reads go through Compose snapshot state, so switching theme recolours
 * every screen at once.
 */
object SiloPlusThemes {

    data class Palette(
        val id: String,
        val name: String,
        val background: Color,
        val page: Color,
        val surface: Color,
        val surfaceVariant: Color,
        val surfaceElevated: Color,
        val primary: Color,
        val onPrimary: Color,
        val text: Color,
        val secondaryText: Color,
        val muted: Color,
        val outline: Color,
        val groupedCell: Color,
        val iconTile: Color,
        val switchOn: Color,
        val separator: Color,
        val border: Color,
        val containerLowest: Color,
        val containerLow: Color,
        val container: Color,
        val containerHigh: Color,
        val containerHighest: Color,
        val navPill: Color,
    )

    /** Silo's own colours, exactly as the app ships them. */
    val Default = Palette(
        id = "silo",
        name = "Silo",
        background = Color(0xFF000000),
        page = Color(0xFF111111),
        surface = Color(0xFF0A0A0A),
        surfaceVariant = Color(0xFF0E0F12),
        surfaceElevated = Color(0xFF15171C),
        primary = Color(0xFFEDEDED),
        onPrimary = Color(0xFF000000),
        text = Color(0xFFEDEDED),
        secondaryText = Color(0xFFEDEDED).copy(alpha = 0.60f),
        muted = Color(0xFF9696A0),
        outline = Color.White.copy(alpha = 0.12f),
        groupedCell = Color(0xFF1C1C1E),
        iconTile = Color(0xFF3A3A3C),
        switchOn = Color(0xFF30D158),
        separator = Color(0xFF38383A),
        border = Color(0xFF28282E),
        containerLowest = Color(0xFF060608),
        containerLow = Color(0xFF141417),
        container = Color(0xFF1C1C20),
        containerHigh = Color(0xFF24242A),
        containerHighest = Color(0xFF2C2C33),
        navPill = Color(0xFF15191F),
    )

    /** A dark theme from a page colour, a card colour and an accent. */
    private fun tinted(id: String, name: String, page: Long, card: Long, accent: Long, text: Long = 0xFFEDEDED, deep: Long = 0xFF000000): Palette {
        val p = Color(page)
        val c = Color(card)
        val a = Color(accent)
        val t = Color(text)
        fun mix(x: Color, y: Color, f: Float) = Color(
            red = x.red + (y.red - x.red) * f,
            green = x.green + (y.green - x.green) * f,
            blue = x.blue + (y.blue - x.blue) * f,
            alpha = 1f,
        )
        return Palette(
            id = id,
            name = name,
            background = Color(deep),
            page = p,
            surface = mix(Color(deep), p, 0.6f),
            surfaceVariant = mix(p, c, 0.35f),
            surfaceElevated = c,
            primary = a,
            onPrimary = Color(0xFF0B0B10),
            text = t,
            secondaryText = t.copy(alpha = 0.62f),
            muted = mix(t, p, 0.4f),
            outline = Color.White.copy(alpha = 0.12f),
            groupedCell = mix(c, Color.White, 0.04f),
            iconTile = mix(c, a, 0.30f),
            switchOn = a,
            separator = mix(c, Color.White, 0.14f),
            border = mix(c, Color.White, 0.08f),
            containerLowest = mix(Color(deep), p, 0.4f),
            containerLow = mix(p, c, 0.5f),
            container = c,
            containerHigh = mix(c, Color.White, 0.06f),
            containerHighest = mix(c, Color.White, 0.10f),
            navPill = mix(c, Color(deep), 0.2f),
        )
    }

    val all: List<Palette> = listOf(
        Default,
        tinted("oled", "OLED Black", 0xFF000000, 0xFF101010, 0xFFFFFFFF),
        tinted("purple", "Silo+ Purple", 0xFF0B0A1E, 0xFF1B1840, 0xFFB7A4FF, deep = 0xFF05040F),
        tinted("midnight", "Midnight Blue", 0xFF081226, 0xFF13234A, 0xFF8EC5FF, deep = 0xFF030814),
        tinted("ocean", "Ocean", 0xFF061A1F, 0xFF0F3038, 0xFF5EEAD4, deep = 0xFF020C0F),
        tinted("forest", "Forest", 0xFF0A1A10, 0xFF16301F, 0xFF86EFAC, deep = 0xFF040C07),
        tinted("sunset", "Sunset", 0xFF1E0F0A, 0xFF3A1D14, 0xFFFFB37A, deep = 0xFF0D0503),
        tinted("rose", "Rose", 0xFF1E0A14, 0xFF3A1528, 0xFFFF9EC7, deep = 0xFF0D0408),
        tinted("crimson", "Crimson", 0xFF1A0608, 0xFF360E12, 0xFFFF6B7A, deep = 0xFF0B0203),
    )

    private const val PREFS = "silo_plus_theme"

    /** The colours every screen reads (theme + CSS overrides). */
    var p: Palette by mutableStateOf(Default)
        private set

    var themeId: String by mutableStateOf(Default.id)
        private set

    var customCss: String by mutableStateOf("")
        private set

    @Volatile private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        themeId = prefs.getString("theme", Default.id) ?: Default.id
        customCss = prefs.getString("css", "") ?: ""
        loaded = true
        recompute(context)
    }

    fun select(context: Context, id: String) {
        themeId = id
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("theme", id).apply()
        recompute(context)
    }

    fun saveCss(context: Context, css: String) {
        customCss = css
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("css", css).apply()
        recompute(context)
    }

    private fun recompute(context: Context) {
        val theme = all.firstOrNull { it.id == themeId } ?: Default
        val result = applyCssVariables(theme, customCss)
        p = result
        // Plugin pages (shared with the TV app) read these from preferences.
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("plugin_css", pluginCss(result, customCss))
            .apply()
    }

    /** CSS colour variables the app understands, and the colour each one sets. */
    val variables: List<Pair<String, String>> = listOf(
        "--background" to "deepest background (page edges, settings)",
        "--page" to "main page background",
        "--surface" to "cards and rows",
        "--card" to "raised cards, menus, sheets",
        "--accent" to "buttons, switches, highlights",
        "--on-accent" to "text on accent buttons",
        "--text" to "main text",
        "--text-secondary" to "secondary text",
        "--border" to "borders and dividers",
        "--settings-cell" to "settings rows",
    )

    private fun applyCssVariables(base: Palette, css: String): Palette {
        if (css.isBlank()) return base
        val vars = HashMap<String, Color>()
        Regex("""--([a-zA-Z0-9-]+)\s*:\s*([^;}\n]+)""").findAll(css).forEach { m ->
            parseColor(m.groupValues[2].trim())?.let { vars[m.groupValues[1].lowercase()] = it }
        }
        if (vars.isEmpty()) return base
        var out = base
        vars["background"]?.let { out = out.copy(background = it, containerLowest = it) }
        vars["page"]?.let { out = out.copy(page = it) }
        vars["surface"]?.let { out = out.copy(surface = it, surfaceVariant = it, containerLow = it) }
        vars["card"]?.let { out = out.copy(surfaceElevated = it, container = it, navPill = it, groupedCell = it) }
        vars["accent"]?.let { out = out.copy(primary = it, switchOn = it) }
        vars["on-accent"]?.let { out = out.copy(onPrimary = it) }
        vars["text"]?.let { out = out.copy(text = it, secondaryText = it.copy(alpha = 0.62f)) }
        vars["text-secondary"]?.let { out = out.copy(secondaryText = it, muted = it) }
        vars["border"]?.let { out = out.copy(border = it, separator = it, outline = it) }
        vars["settings-cell"]?.let { out = out.copy(groupedCell = it) }
        return out
    }

    /** #rgb, #rgba, #rrggbb, #rrggbbaa, rgb(r,g,b) and rgba(r,g,b,a). */
    fun parseColor(raw: String): Color? {
        val s = raw.trim().removeSuffix("!important").trim().lowercase()
        if (s.startsWith("#")) {
            val h = s.drop(1)
            val full = when (h.length) {
                3, 4 -> h.map { "$it$it" }.joinToString("")
                6, 8 -> h
                else -> return null
            }
            val v = full.toLongOrNull(16) ?: return null
            return if (full.length == 6) {
                Color(0xFF000000 or v)
            } else {
                val rgb = v shr 8
                val a = v and 0xFF
                Color((a shl 24) or rgb)
            }
        }
        val m = Regex("""rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)\s*(?:,\s*([\d.]+%?)\s*)?\)""").find(s) ?: return null
        val r = m.groupValues[1].toFloatOrNull() ?: return null
        val g = m.groupValues[2].toFloatOrNull() ?: return null
        val b = m.groupValues[3].toFloatOrNull() ?: return null
        val aRaw = m.groupValues[4]
        val a = when {
            aRaw.isEmpty() -> 1f
            aRaw.endsWith("%") -> (aRaw.dropLast(1).toFloatOrNull() ?: 100f) / 100f
            else -> aRaw.toFloatOrNull() ?: 1f
        }
        return Color(red = (r / 255f).coerceIn(0f, 1f), green = (g / 255f).coerceIn(0f, 1f), blue = (b / 255f).coerceIn(0f, 1f), alpha = a.coerceIn(0f, 1f))
    }

    private fun hex(c: Color): String {
        val argb = c.toArgb()
        val a = (argb ushr 24) and 0xFF
        val rgb = argb and 0xFFFFFF
        return if (a == 0xFF) String.format("#%06X", rgb) else String.format("#%06X%02X", rgb, a)
    }

    /**
     * What plugin pages get: the theme's colours as the variables Silo+'s
     * plugin pages use, then the custom CSS.
     */
    private fun pluginCss(t: Palette, css: String): String {
        if (t.id == Default.id && css.isBlank()) return ""
        val vars = if (t.id == Default.id) {
            ""
        } else {
            ":root{--bg:${hex(t.background)};--panel:${hex(t.surfaceElevated.copy(alpha = 0.78f))};" +
                "--panel2:${hex(t.containerHigh.copy(alpha = 0.8f))};--tx:${hex(t.text)};--mut:${hex(t.muted)};" +
                "--acc:${hex(t.primary)};--acc2:${hex(t.primary)};--line:${hex(t.border)}}" +
                "html,body{background:${hex(t.background)}!important}"
        }
        return vars + "\n" + css
    }
}
