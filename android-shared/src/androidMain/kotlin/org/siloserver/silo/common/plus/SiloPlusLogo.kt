package org.siloserver.silo.common.plus

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Silo+: the logo in the app's top bar. Silo's own wordmark, one of a few
 * Silo+ logos (drawn in the theme's colours), or your own picture from a file
 * or a link. Kept on the device.
 */
object SiloPlusLogo {

    data class Choice(val id: String, val name: String)

    const val SILO = "silo"
    const val CUSTOM = "custom"

    val choices = listOf(
        Choice(SILO, "Silo"),
        Choice("plus", "Silo+"),
        Choice("outline", "Outline"),
        Choice("gradient", "Gradient"),
        Choice("badge", "Badge"),
        Choice(CUSTOM, "Your own"),
    )

    private const val PREFS = "silo_plus_theme"
    private const val MAX_SIDE = 1024

    /** The chosen logo; drawing reads it, so a change shows at once. */
    var logoId: String by mutableStateOf(SILO)
        private set

    /** Goes up when your own picture changes, so it is loaded again. */
    var customVersion: Int by mutableStateOf(0)
        private set

    @Volatile private var loaded = false
    private var cachedVersion = -1
    private var cached: ImageBitmap? = null

    fun ensureLoaded(context: Context) {
        if (loaded) return
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        logoId = sp.getString("logo", SILO) ?: SILO
        if (logoId == CUSTOM && !customFile(context).exists()) logoId = SILO
        loaded = true
    }

    /** The custom picture's bytes (PNG), for Set up a TV. */
    internal fun customBytes(context: Context): ByteArray? = customFile(context).takeIf { it.exists() }?.readBytes()

    /** Takes a logo sent from a phone: the picture (already a PNG) and the choice. */
    internal fun importFrom(context: Context, png: ByteArray?, id: String) {
        if (png != null) {
            customFile(context).writeBytes(png)
            customVersion++
        }
        loaded = false
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("logo", id).apply()
        ensureLoaded(context)
    }

    fun name(id: String = logoId) = choices.firstOrNull { it.id == id }?.name ?: "Silo"

    fun select(context: Context, id: String) {
        if (id == CUSTOM && !customFile(context).exists()) return
        logoId = id
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("logo", id).apply()
    }

    fun hasCustom(context: Context) = customFile(context).exists()

    private fun customFile(context: Context) = File(context.applicationContext.filesDir, "silo_plus_logo.png")

    /** Uses a picture picked on the device (PNG, JPG, WebP…) as the logo. */
    suspend fun setCustom(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("Couldn't open that picture")
        save(context, bytes)
    }

    /** Downloads a picture from a link and uses it as the logo. */
    suspend fun setCustom(context: Context, link: String) = withContext(Dispatchers.IO) {
        val url = link.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
        val c = URL(url).openConnection() as HttpURLConnection
        val bytes = try {
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.instanceFollowRedirects = true
            if (c.responseCode !in 200..299) throw IOException("The link answered HTTP ${c.responseCode}")
            c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
        save(context, bytes)
    }

    private suspend fun save(context: Context, bytes: ByteArray) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("That isn't a picture Silo+ can read")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE * 2) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("That isn't a picture Silo+ can read")
        val side = maxOf(bmp.width, bmp.height)
        if (side > MAX_SIDE) {
            val f = MAX_SIDE.toFloat() / side
            bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt().coerceAtLeast(1), (bmp.height * f).toInt().coerceAtLeast(1), true)
        }
        customFile(context).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        withContext(Dispatchers.Main) {
            customVersion++
            select(context, CUSTOM)
        }
    }

    internal fun customBitmap(context: Context, version: Int): ImageBitmap? {
        if (version == cachedVersion && cached != null) return cached
        cached = runCatching { BitmapFactory.decodeFile(customFile(context).path)?.asImageBitmap() }.getOrNull()
        cachedVersion = version
        return cached
    }
}

/**
 * The top-bar logo: [silo] (Silo's own wordmark) unless another logo is
 * chosen in Themes. [show] draws a given choice, for previews.
 */
@Composable
fun SiloPlusLogoImage(
    silo: Painter,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    show: String? = null,
) {
    val context = LocalContext.current
    SiloPlusLogo.ensureLoaded(context)
    val id = show ?: SiloPlusLogo.logoId
    val version = SiloPlusLogo.customVersion
    when (id) {
        SiloPlusLogo.SILO -> Image(painter = silo, contentDescription = contentDescription, contentScale = ContentScale.Fit, modifier = with(SiloPlusHat) { modifier.santaHatOnWordmark() })
        SiloPlusLogo.CUSTOM -> {
            val bmp = remember(version) { SiloPlusLogo.customBitmap(context, version) }
            if (bmp != null) {
                Image(bitmap = bmp, contentDescription = contentDescription, contentScale = ContentScale.Fit, modifier = modifier)
            } else {
                Image(painter = silo, contentDescription = contentDescription, contentScale = ContentScale.Fit, modifier = with(SiloPlusHat) { modifier.santaHatOnWordmark() })
            }
        }
        else -> DrawnLogo(id, modifier)
    }
}

/** The Silo+ logos, drawn as text in the theme's colours so they suit every theme. */
@Composable
private fun DrawnLogo(id: String, modifier: Modifier) {
    val p = SiloPlusThemes.p
    val density = LocalDensity.current
    BoxWithConstraints(modifier, contentAlignment = Alignment.CenterStart) {
        val h = maxHeight
        val size = with(density) { (h * 0.62f).toSp() }
        val bold = FontWeight.Bold
        // Christmas: a Santa hat on the first letter (see SiloPlusHat).
        var layout by remember(id) { mutableStateOf<TextLayoutResult?>(null) }
        val hat = with(SiloPlusHat) { Modifier.santaHatOnFirstLetter({ layout }, lowercase = id == "gradient") }
        val onLayout: (TextLayoutResult) -> Unit = { layout = it }
        when (id) {
            "plus" -> BasicText(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = p.text)) { append("Silo") }
                    withStyle(SpanStyle(color = p.primary)) { append("+") }
                },
                style = TextStyle(fontSize = size, fontWeight = bold, letterSpacing = (-0.02).em),
                maxLines = 1,
                overflow = TextOverflow.Clip,
                modifier = hat,
                onTextLayout = onLayout,
            )
            "outline" -> Box(
                Modifier
                    .fillMaxHeight(0.86f)
                    .border(1.5.dp, p.text, RoundedCornerShape(percent = 24))
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "SILO+",
                    style = TextStyle(color = p.text, fontSize = with(density) { (h * 0.42f).toSp() }, fontWeight = bold, letterSpacing = 0.12.em),
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    modifier = hat,
                    onTextLayout = onLayout,
                )
            }
            "gradient" -> BasicText(
                text = "silo+",
                style = TextStyle(
                    brush = Brush.linearGradient(listOf(p.primary, Color(0xFF6EC6FF), p.text)),
                    fontSize = size,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.03).em,
                ),
                maxLines = 1,
                overflow = TextOverflow.Clip,
                modifier = hat,
                onTextLayout = onLayout,
            )
            else -> Box(
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(1f)
                    .background(p.primary, RoundedCornerShape(percent = 26)),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "S+",
                    style = TextStyle(color = p.onPrimary, fontSize = with(density) { (h * 0.48f).toSp() }, fontWeight = FontWeight.ExtraBold),
                    maxLines = 1,
                    modifier = hat,
                    onTextLayout = onLayout,
                )
            }
        }
    }
}
