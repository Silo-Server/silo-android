package org.siloserver.silo.common.settings

import android.content.Context
import android.content.res.Resources
import android.graphics.Color as AndroidColor
import android.view.accessibility.CaptioningManager
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitleBackgroundStylePreset
import org.siloserver.silo.model.settings.SubtitleFontSizePreset

/**
 * Android's own caption preferences (Accessibility > Caption preferences),
 * which "Use system captions" follows. Android has no setting for SDH or
 * forced-only captions.
 */
data class DeviceCaptions(
    /** Captions are switched on for the whole device. */
    val enabled: Boolean,
    /** The caption language; null when it is left at the device's language. */
    val locale: Locale?,
    val fontScale: Float,
    val style: CaptioningManager.CaptionStyle,
)

/** The language to turn subtitles on in; null while the device's captions are off. */
val DeviceCaptions.subtitleLanguage: String?
    get() = if (enabled) (locale ?: Resources.getSystem().configuration.locales[0]).toLanguageTag() else null

/**
 * The device's caption preferences now and after every change to them. Null
 * where Android has no captioning service.
 */
internal fun deviceCaptionsFlow(context: Context): Flow<DeviceCaptions?> = callbackFlow {
    val manager = context.getSystemService(Context.CAPTIONING_SERVICE) as? CaptioningManager
    fun send() {
        trySend(manager?.let { DeviceCaptions(it.isEnabled, it.locale, it.fontScale, it.userStyle) })
    }
    val listener = object : CaptioningManager.CaptioningChangeListener() {
        override fun onEnabledChanged(enabled: Boolean) = send()
        override fun onUserStyleChanged(userStyle: CaptioningManager.CaptionStyle) = send()
        override fun onLocaleChanged(locale: Locale?) = send()
        override fun onFontScaleChanged(fontScale: Float) = send()
    }
    manager?.addCaptioningChangeListener(listener)
    send()
    awaitClose { manager?.removeCaptioningChangeListener(listener) }
}.conflate()
    // The service calls its listeners on the main thread, and wants them added there.
    .flowOn(Dispatchers.Main.immediate)

/**
 * [captions] on the shared [SubtitleAppearance] model — the Android analogue
 * of tvOS's "Match Device Settings" subtitle toggle, which defers to the OS
 * caption style. Position is not part of the system style and keeps the app
 * value, and so does anything the style leaves unset. What the model can't
 * hold (font, window, other edges) reaches the player as the style itself.
 */
fun deviceCaptioningAppearance(captions: DeviceCaptions, base: SubtitleAppearance): SubtitleAppearance {
    val style = captions.style

    val fontColor = style.takeIf { it.hasForegroundColor() }?.foregroundColor
    val backgroundColor = style.takeIf { it.hasBackgroundColor() }?.backgroundColor
    val edgeType = style.takeIf { it.hasEdgeType() }?.edgeType
    val edgeColor = style.takeIf { it.hasEdgeColor() }?.edgeColor

    val foregroundAlpha = fontColor?.let { AndroidColor.alpha(it) }
    val backgroundAlpha = backgroundColor?.let { AndroidColor.alpha(it) }
    val backgroundStyle = when {
        backgroundAlpha == null -> SubtitleBackgroundStylePreset.Box
        backgroundAlpha == 0 -> SubtitleBackgroundStylePreset.None
        else -> SubtitleBackgroundStylePreset.Box
    }

    return SubtitleAppearance(
        fontSize = fontSizePresetFor(captions.fontScale),
        fontFamily = base.fontFamily,
        fontColor = fontColor?.let(::rgbHex) ?: base.fontColor,
        textOpacity = foregroundAlpha?.let { (it * 100 / 255).coerceIn(1, 100) } ?: base.textOpacity,
        backgroundColor = backgroundColor?.let(::rgbHex) ?: base.backgroundColor,
        backgroundStyle = backgroundStyle,
        backgroundOpacity = backgroundAlpha?.let { (it * 100) / 255 } ?: base.backgroundOpacity,
        textOutline = edgeType == CaptioningManager.CaptionStyle.EDGE_TYPE_OUTLINE,
        textOutlineColor = edgeColor?.let(::rgbHex) ?: base.textOutlineColor,
        position = base.position,
    ).sanitized()
}

private fun fontSizePresetFor(scale: Float): SubtitleFontSizePreset = when {
    scale < 0.75f -> SubtitleFontSizePreset.Small
    scale < 1.0f -> SubtitleFontSizePreset.Medium
    scale < 1.25f -> SubtitleFontSizePreset.Large
    scale < 1.75f -> SubtitleFontSizePreset.XLarge
    else -> SubtitleFontSizePreset.XXLarge
}

private fun rgbHex(color: Int): String =
    "#%02x%02x%02x".format(
        AndroidColor.red(color),
        AndroidColor.green(color),
        AndroidColor.blue(color),
    )
