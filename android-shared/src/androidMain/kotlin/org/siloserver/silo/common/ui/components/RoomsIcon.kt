package org.siloserver.silo.common.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Play on: a TV with a speaker in front of it, as silo-apple's `tv.and.hifispeaker.fill`. */
val RoomsIcon: ImageVector by lazy {
    ImageVector.Builder("Rooms", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeAlpha = 0.62f, strokeLineWidth = 1.7f, strokeLineCap = StrokeCap.Round) {
            moveTo(12.4f, 16.2f)
            lineTo(4.3f, 16.2f)
            arcToRelative(2f, 2f, 0f, isMoreThanHalf = false, isPositiveArc = true, -2f, -2f)
            lineTo(2.3f, 6.3f)
            arcToRelative(2f, 2f, 0f, isMoreThanHalf = false, isPositiveArc = true, 2f, -2f)
            lineTo(17.7f, 4.3f)
            arcToRelative(2f, 2f, 0f, isMoreThanHalf = false, isPositiveArc = true, 2f, 2f)
            lineTo(19.7f, 8f)
            moveTo(7.4f, 19.6f)
            lineTo(12.4f, 19.6f)
        }
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
            moveTo(16.4f, 10.2f)
            lineTo(20.4f, 10.2f)
            arcToRelative(1.7f, 1.7f, 0f, isMoreThanHalf = false, isPositiveArc = true, 1.7f, 1.7f)
            lineTo(22.1f, 19.7f)
            arcToRelative(1.7f, 1.7f, 0f, isMoreThanHalf = false, isPositiveArc = true, -1.7f, 1.7f)
            lineTo(16.4f, 21.4f)
            arcToRelative(1.7f, 1.7f, 0f, isMoreThanHalf = false, isPositiveArc = true, -1.7f, -1.7f)
            lineTo(14.7f, 11.9f)
            arcToRelative(1.7f, 1.7f, 0f, isMoreThanHalf = false, isPositiveArc = true, 1.7f, -1.7f)
            close()
            circle(18.4f, 13f, 0.95f)
            circle(18.4f, 17.6f, 2.1f)
            circle(18.4f, 17.6f, 0.85f)
        }
    }.build()
}

private fun PathBuilder.circle(x: Float, y: Float, radius: Float) {
    moveTo(x - radius, y)
    arcToRelative(radius, radius, 0f, isMoreThanHalf = true, isPositiveArc = true, radius * 2, 0f)
    arcToRelative(radius, radius, 0f, isMoreThanHalf = true, isPositiveArc = true, -radius * 2, 0f)
    close()
}
