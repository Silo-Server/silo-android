package org.siloserver.silo.common.player

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.os.Build
import android.util.Log
import androidx.core.content.res.ResourcesCompat
import org.siloserver.silo.common.R
import org.siloserver.silo.model.settings.SubtitleAppearance
import androidx.compose.ui.text.font.FontFamily as ComposeFontFamily

/**
 * Bundled Arabic faces for text subtitles (SRT, WebVTT).
 *
 * Media3 draws a cue in one typeface, and the system generics carry no Arabic,
 * so every Font choice drew Arabic letters in the device's own Arabic fallback:
 * the same face for Sans-serif, Serif and Monospace, and a different face on
 * each device. A cue with Arabic letters draws in the bundled face for the
 * choice instead, Noto Naskh Arabic for Serif and Noto Sans Arabic otherwise
 * (Arabic has no monospaced style), as the web player does. Other cues keep the
 * system generic, so Latin captions keep their glyphs and line height.
 *
 * The fonts are subset to the Arabic code points the web's unicode-range covers,
 * and their line metrics and bounds are set to the system generics' (Roboto,
 * Noto Serif and Droid Sans Mono share them), so an Arabic cue keeps the height
 * it had when its letters came from the system fallback. See
 * THIRD_PARTY_NOTICES.md.
 */
object ArabicSubtitleTypeface {
    private const val TAG = "ArabicSubtitleTypeface"

    /**
     * Loaded faces by family; a null value records a load that failed. Only the
     * main thread touches it (player setup and the previews' composition).
     */
    private val cache = HashMap<String, Typeface?>()

    /**
     * Whether [text] has a character the bundled faces draw: the Arabic blocks
     * plus the reversed comma and semicolon. The invisible Arabic Letter Mark
     * (U+061C) alone doesn't count, so it can't switch a Latin cue's face.
     */
    fun appliesTo(text: CharSequence?): Boolean = text?.any(::isArabic) == true

    private fun isArabic(char: Char): Boolean = char != '\u061C' && (
        char in '\u0600'..'\u06FF' || char in '\u0750'..'\u077F' || char in '\u0870'..'\u08FF' ||
            char in '\uFB50'..'\uFDFF' || char in '\uFE70'..'\uFEFC' || char == '\u204F' || char == '\u2E41'
        )

    /**
     * The face for Arabic cues under [family], or null when [family] is not one
     * of the three generics (an Apple font name keeps today's behavior) or the
     * font fails to load, so the caller keeps the system generic.
     */
    fun forFamily(context: Context, family: String): Typeface? {
        val fontRes = when (family) {
            SubtitleAppearance.SERIF -> R.font.noto_naskh_arabic_subtitle
            SubtitleAppearance.SANS_SERIF, SubtitleAppearance.MONOSPACE -> R.font.noto_sans_arabic_subtitle
            else -> return null
        }
        if (cache.containsKey(family)) return cache[family]
        val typeface = try {
            load(context, fontRes, family)
        } catch (e: Exception) {
            Log.w(TAG, "Arabic subtitle face for $family didn't load; using the system font", e)
            null
        }
        cache[family] = typeface
        return typeface
    }

    /**
     * From Android 10 the Arabic face falls back to the chosen generic, so Latin
     * words inside an Arabic cue stay in that family. Before that, a font from a
     * resource can only fall back to the system default.
     */
    private fun load(context: Context, fontRes: Int, generic: String): Typeface? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val arabic = FontFamily.Builder(Font.Builder(context.resources, fontRes).build()).build()
            Typeface.CustomFallbackBuilder(arabic).setSystemFallback(generic).build()
        } else {
            ResourcesCompat.getFont(context, fontRes)
        }

    /**
     * The family a settings preview draws [text] in, matching the player: the
     * Arabic face when the text is Arabic (an Arabic interface translates the
     * sample line), otherwise the generic.
     */
    fun previewFontFamily(context: Context, family: String, text: CharSequence): ComposeFontFamily {
        if (appliesTo(text)) forFamily(context, family)?.let { return ComposeFontFamily(it) }
        return when (family.lowercase()) {
            SubtitleAppearance.SERIF -> ComposeFontFamily.Serif
            SubtitleAppearance.MONOSPACE -> ComposeFontFamily.Monospace
            else -> ComposeFontFamily.SansSerif
        }
    }
}
