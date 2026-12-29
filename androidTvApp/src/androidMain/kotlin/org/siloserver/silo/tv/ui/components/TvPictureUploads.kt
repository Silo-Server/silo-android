package org.siloserver.silo.tv.ui.components

import android.graphics.Bitmap
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.core.graphics.createBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Keeps Android's picture uploader open while this is on screen.
 *
 * Android 10 to 13 close it as soon as no picture has loaded for a few
 * seconds. Opening it again takes up to a frame and holds up all other
 * drawing, so the first picture after a pause could make the interface
 * stutter. A one-pixel picture now and then is enough to keep it. Android 14
 * waits a full minute.
 */
@Composable
internal fun KeepPictureUploadsOpen() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Build.VERSION.SDK_INT > Build.VERSION_CODES.TIRAMISU) return
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            keepUploading()
        }
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
private suspend fun keepUploading(): Unit = withContext(Dispatchers.Default) {
    val pixel = createBitmap(1, 1)
    while (true) {
        // None means this device can't, so there is nothing to keep open.
        val uploaded = pixel.copy(Bitmap.Config.HARDWARE, false) ?: return@withContext
        uploaded.recycle()
        delay(UploadIntervalMillis)
    }
}

/** Android closes the uploader if its last picture is over 2 seconds old when it looks. */
private const val UploadIntervalMillis = 1_700L
