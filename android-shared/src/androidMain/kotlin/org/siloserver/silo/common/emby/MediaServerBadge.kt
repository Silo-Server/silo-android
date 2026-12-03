package org.siloserver.silo.common.emby

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Silo+'s marks for the media servers it can sign in to: a rounded square in
 * the service's colour with its initial. Simple letter marks, not the
 * services' own logos.
 */
object MediaServerBadge {

    const val PLEX = EmbyClient.PLEX
    const val SILO = "silo"

    private fun colours(kind: String): IntArray = when (kind) {
        EmbyClient.JELLYFIN -> intArrayOf(0xFF7B5CD6.toInt(), 0xFF1FA2E0.toInt())
        PLEX -> intArrayOf(0xFFE5A00D.toInt(), 0xFFCC8A00.toInt())
        SILO -> intArrayOf(0xFF3A3F4B.toInt(), 0xFF1E2128.toInt())
        else -> intArrayOf(0xFF4CAF50.toInt(), 0xFF2E8B3A.toInt())
    }

    private fun letter(kind: String) = when (kind) {
        EmbyClient.JELLYFIN -> "J"
        PLEX -> "P"
        SILO -> "S"
        else -> "E"
    }

    /** The badge as a plain view, for the server screens. */
    fun view(context: Context, kind: String, sizePx: Int): View = TextView(context).apply {
        text = letter(kind)
        gravity = Gravity.CENTER
        setTextColor(if (kind == PLEX) 0xFF1B1B1B.toInt() else 0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx * 0.58f)
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, colours(kind)).apply {
            cornerRadius = sizePx * 0.26f
        }
    }

    /** Single-colour icons for menus (the menus tint them): the initial cut out of a rounded square. */
    val Emby: ImageVector by lazy { icon("Emby") { letterE() } }
    val Jellyfin: ImageVector by lazy { icon("Jellyfin") { letterJ() } }
    val Plex: ImageVector by lazy { icon("Plex") { letterP() } }

    fun icon(kind: String): ImageVector = when (kind) {
        EmbyClient.JELLYFIN -> Jellyfin
        PLEX -> Plex
        else -> Emby
    }

    private fun icon(name: String, cutout: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name = "SiloPlus.$name", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
                // Rounded square, 2..22 with corner radius 5.
                moveTo(7f, 2f)
                lineTo(17f, 2f)
                arcTo(5f, 5f, 0f, false, true, 22f, 7f)
                lineTo(22f, 17f)
                arcTo(5f, 5f, 0f, false, true, 17f, 22f)
                lineTo(7f, 22f)
                arcTo(5f, 5f, 0f, false, true, 2f, 17f)
                lineTo(2f, 7f)
                arcTo(5f, 5f, 0f, false, true, 7f, 2f)
                close()
                cutout()
            }
        }.build()

    private fun PathBuilder.poly(vararg pts: Float) {
        moveTo(pts[0], pts[1])
        var i = 2
        while (i < pts.size) {
            lineTo(pts[i], pts[i + 1])
            i += 2
        }
        close()
    }

    private fun PathBuilder.letterE() = poly(
        8f, 6.5f, 16f, 6.5f, 16f, 9f, 10.5f, 9f, 10.5f, 10.75f, 15f, 10.75f, 15f, 13.25f,
        10.5f, 13.25f, 10.5f, 15f, 16f, 15f, 16f, 17.5f, 8f, 17.5f,
    )

    private fun PathBuilder.letterJ() = poly(
        10f, 6.5f, 16f, 6.5f, 16f, 9f, 14.5f, 9f, 14.5f, 17.5f, 8f, 17.5f, 8f, 13.5f,
        10.5f, 13.5f, 10.5f, 15f, 12f, 15f, 12f, 9f, 10f, 9f,
    )

    private fun PathBuilder.letterP() {
        poly(8f, 6.5f, 14.5f, 6.5f, 16.5f, 8.5f, 16.5f, 11f, 14.5f, 13f, 10.5f, 13f, 10.5f, 17.5f, 8f, 17.5f)
        poly(10.5f, 9f, 13.5f, 9f, 14f, 9.5f, 14f, 10f, 13.5f, 10.5f, 10.5f, 10.5f)
    }
}
