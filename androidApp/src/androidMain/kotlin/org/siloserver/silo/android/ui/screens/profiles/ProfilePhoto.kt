package org.siloserver.silo.android.ui.screens.profiles

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.max

private const val MAX_PHOTO_SIDE = 1024
private const val PHOTO_QUALITY = 90

/**
 * The picked photo as an upright JPEG of at most [MAX_PHOTO_SIDE] pixels a side,
 * or null when it can't be read. Only the pixels are encoded again, so what the
 * camera recorded beside them (where and when it was taken) stays on the device.
 */
internal suspend fun readProfilePhoto(resolver: ContentResolver, uri: Uri): ByteArray? = withContext(Dispatchers.IO) {
    try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longSide = max(bounds.outWidth, bounds.outHeight)
        if (longSide <= 0) return@withContext null

        // Power-of-two sampling keeps a large photo from being decoded in full.
        val sampling = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(max(1, longSide / MAX_PHOTO_SIDE))
        }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, sampling) }
            ?: return@withContext null
        val orientation = resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
        val transform = uprightMatrix(orientation).apply {
            val scale = MAX_PHOTO_SIDE.toFloat() / max(decoded.width, decoded.height)
            if (scale < 1f) postScale(scale, scale)
        }
        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, transform, true)
        val opaque = if (upright.hasAlpha()) upright.onWhite() else upright
        ByteArrayOutputStream().also { opaque.compress(Bitmap.CompressFormat.JPEG, PHOTO_QUALITY, it) }.toByteArray()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        // The picker's grant ended, for example when a cloud photo was removed.
        null
    }
}

/** A JPEG has no transparency, and would show see-through parts as black. */
private fun Bitmap.onWhite(): Bitmap {
    val opaque = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    Canvas(opaque).apply {
        drawColor(Color.WHITE)
        drawBitmap(this@onWhite, 0f, 0f, null)
    }
    return opaque
}

private fun uprightMatrix(orientation: Int?) = Matrix().apply {
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            postRotate(90f)
            postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            postRotate(270f)
            postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
    }
}
