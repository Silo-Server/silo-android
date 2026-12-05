package org.siloserver.silo.common.plus

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.res.ResourcesCompat
import org.siloserver.silo.common.R

/**
 * Silo+ (phone and TV): colour themes, fonts and custom CSS.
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
 *
 * Each theme comes with a font; the viewer can follow it or pick another.
 * Fonts are open-licensed faces from Google Fonts bundled with the app.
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
        /** The font this theme suggests (a [FontChoice] id). */
        val font: String = APP_FONT,
    )

    /** A font the viewer can pick. [family] null means the app's own face. */
    data class FontChoice(val id: String, val name: String, val description: String, val family: FontFamily?, val res: Int)

    const val APP_FONT = "app"
    const val THEME_FONT = "theme"

    @OptIn(ExperimentalTextApi::class)
    private fun variable(res: Int): FontFamily = FontFamily(
        listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold, FontWeight.Black).map { w ->
            Font(res, w, variationSettings = FontVariation.Settings(FontVariation.weight(w.weight)))
        },
    )

    val fonts: List<FontChoice> = listOf(
        FontChoice(APP_FONT, "Silo", "The app's own font", null, 0),
        FontChoice(
            "poppins", "Poppins", "Round and geometric",
            FontFamily(
                Font(R.font.plus_poppins_regular, FontWeight.Normal),
                Font(R.font.plus_poppins_medium, FontWeight.Medium),
                Font(R.font.plus_poppins_semibold, FontWeight.SemiBold),
                Font(R.font.plus_poppins_bold, FontWeight.Bold),
                Font(R.font.plus_poppins_bold, FontWeight.Black),
            ),
            R.font.plus_poppins_regular,
        ),
        FontChoice("montserrat", "Montserrat", "Wide and modern", variable(R.font.plus_montserrat), R.font.plus_montserrat),
        FontChoice("nunito", "Nunito", "Soft and friendly", variable(R.font.plus_nunito), R.font.plus_nunito),
        FontChoice("lexend", "Lexend", "Easy to read from the sofa", variable(R.font.plus_lexend), R.font.plus_lexend),
        FontChoice("space", "Space Grotesk", "Clean and techy", variable(R.font.plus_space_grotesk), R.font.plus_space_grotesk),
        FontChoice("comfortaa", "Comfortaa", "Rounded and playful", variable(R.font.plus_comfortaa), R.font.plus_comfortaa),
        FontChoice("oswald", "Oswald", "Tall and bold, like a scoreboard", variable(R.font.plus_oswald), R.font.plus_oswald),
        FontChoice("playfair", "Playfair Display", "Elegant serif, like a film poster", variable(R.font.plus_playfair_display), R.font.plus_playfair_display),
        FontChoice("orbitron", "Orbitron", "Futuristic, arcade style", variable(R.font.plus_orbitron), R.font.plus_orbitron),
        FontChoice("serif", "Serif", "Classic book style (from the device)", FontFamily.Serif, 0),
        FontChoice("mono", "Monospace", "Typewriter style (from the device)", FontFamily.Monospace, 0),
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
    private fun tinted(id: String, name: String, page: Long, card: Long, accent: Long, text: Long = 0xFFEDEDED, deep: Long = 0xFF000000, font: String = APP_FONT): Palette {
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
            font = font,
        )
    }

    val all: List<Palette> = listOf(
        Default,
        tinted("oled", "OLED Black", 0xFF000000, 0xFF101010, 0xFFFFFFFF, font = "space"),
        tinted("purple", "Silo+ Purple", 0xFF0B0A1E, 0xFF1B1840, 0xFFB7A4FF, deep = 0xFF05040F, font = "poppins"),
        tinted("midnight", "Midnight Blue", 0xFF081226, 0xFF13234A, 0xFF8EC5FF, deep = 0xFF030814, font = "montserrat"),
        tinted("ocean", "Ocean", 0xFF061A1F, 0xFF0F3038, 0xFF5EEAD4, deep = 0xFF020C0F, font = "nunito"),
        tinted("forest", "Forest", 0xFF0A1A10, 0xFF16301F, 0xFF86EFAC, deep = 0xFF040C07, font = "lexend"),
        tinted("sunset", "Sunset", 0xFF1E0F0A, 0xFF3A1D14, 0xFFFFB37A, deep = 0xFF0D0503, font = "comfortaa"),
        tinted("rose", "Rose", 0xFF1E0A14, 0xFF3A1528, 0xFFFF9EC7, deep = 0xFF0D0408, font = "nunito"),
        tinted("crimson", "Crimson", 0xFF1A0608, 0xFF360E12, 0xFFFF6B7A, deep = 0xFF0B0203, font = "oswald"),
        tinted("cinema", "Cinema Gold", 0xFF0D0B07, 0xFF221C10, 0xFFF5C451, deep = 0xFF050402, font = "playfair"),
        tinted("arcade", "Arcade", 0xFF050B0A, 0xFF0E2420, 0xFF39FF88, deep = 0xFF000403, font = "orbitron"),
        tinted("matchday", "Matchday", 0xFF07121D, 0xFF102A44, 0xFFFFD60A, deep = 0xFF02070C, font = "oswald"),
    )

    private const val PREFS = "silo_plus_theme"

    /** The colours every screen reads (theme + CSS overrides). */
    var p: Palette by mutableStateOf(Default)
        private set

    var themeId: String by mutableStateOf(Default.id)
        private set

    var customCss: String by mutableStateOf("")
        private set

    /**
     * Screen fit: how far in from each edge (percent of the screen) the app
     * draws, for TVs that cut off the edges of the picture (overscan).
     */
    var screenInset: Int by mutableStateOf(0)
        private set

    /** Screen fit as a fraction of the screen (0.0 to 0.1). */
    val insetFraction: Float get() = screenInset / 100f

    const val MAX_INSET = 10

    /** TV menu layout: "top" (Silo's top bar) or "side" (a sidebar on the left). */
    var tvMenu: String by mutableStateOf("top")
        private set

    /** Whether the TV menu shows Silo's For You and Calendar tabs. */
    var showForYouCalendar: Boolean by mutableStateOf(false)
        private set

    fun setTvMenu(context: Context, value: String) {
        tvMenu = if (value == "side") "side" else "top"
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("tv_menu", tvMenu).apply()
    }

    /** Phone menu layout: "bottom" (the tab bar) or "side" (a sidebar on the left). */
    var phoneMenu: String by mutableStateOf("bottom")
        private set

    fun setPhoneMenu(context: Context, value: String) {
        phoneMenu = if (value == "side") "side" else "bottom"
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("phone_menu", phoneMenu).apply()
    }

    fun setShowForYouCalendar(context: Context, value: Boolean) {
        showForYouCalendar = value
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("tv_foryou_calendar", value).apply()
    }

    /** The picked font id, or [THEME_FONT] to follow the theme. */
    var fontId: String by mutableStateOf(THEME_FONT)
        private set

    /** The font in use, after following the theme. */
    val activeFont: FontChoice
        get() {
            val id = if (fontId == THEME_FONT) p.font else fontId
            return fonts.firstOrNull { it.id == id } ?: fonts.first()
        }

    /** The font family to use instead of [default], or [default] for the app's own face. */
    fun family(default: FontFamily): FontFamily = activeFont.family ?: default

    /** The font for classic Android views (the Live TV player), or null for the system face. */
    fun typeface(context: Context, bold: Boolean = false): Typeface? {
        val f = activeFont
        val base = when {
            f.res != 0 -> runCatching { ResourcesCompat.getFont(context, f.res) }.getOrNull()
            f.family == FontFamily.Serif -> Typeface.SERIF
            f.family == FontFamily.Monospace -> Typeface.MONOSPACE
            else -> null
        } ?: return if (bold) Typeface.DEFAULT_BOLD else null
        return if (!bold) base
        else if (android.os.Build.VERSION.SDK_INT >= 28) Typeface.create(base, 700, false)
        else Typeface.create(base, Typeface.BOLD)
    }

    @Volatile private var loaded = false

    /** Goes up whenever the look changes, so screens built before can rebuild. */
    @Volatile var version = 0
        private set

    fun ensureLoaded(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        themeId = prefs.getString("theme", Default.id) ?: Default.id
        customCss = prefs.getString("css", "") ?: ""
        fontId = prefs.getString("font", THEME_FONT) ?: THEME_FONT
        // TVs often cut a little off each edge; start them a touch in.
        val tv = context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
        screenInset = prefs.getInt("inset", if (tv) 3 else 0).coerceIn(0, MAX_INSET)
        // The sidebar layout was removed (the remote couldn't leave it): always the top bar.
        tvMenu = "top"
        showForYouCalendar = prefs.getBoolean("tv_foryou_calendar", false)
        phoneMenu = if (prefs.getString("phone_menu", "bottom") == "side") "side" else "bottom"
        loaded = true
        recompute(context)
    }

    /** Reads the saved look again (after Set up from phone wrote it), and tells built screens to rebuild. */
    fun reload(context: Context) {
        loaded = false
        ensureLoaded(context)
        version++
    }

    fun select(context: Context, id: String) {
        version++
        themeId = id
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("theme", id).apply()
        recompute(context)
    }

    fun selectFont(context: Context, id: String) {
        version++
        fontId = id
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("font", id).apply()
    }

    fun setScreenInset(context: Context, percent: Int) {
        screenInset = percent.coerceIn(0, MAX_INSET)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("inset", screenInset).apply()
    }

    fun saveCss(context: Context, css: String) {
        version++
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
