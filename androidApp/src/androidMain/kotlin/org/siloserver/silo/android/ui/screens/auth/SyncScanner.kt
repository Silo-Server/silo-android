package org.siloserver.silo.android.ui.screens.auth

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.hardware.Camera
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import java.util.concurrent.Executors
import org.siloserver.silo.common.R as CommonR

@Composable
internal fun SyncQr(value: String) {
    val grid = remember(value) { QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 1, 1) }
    Canvas(Modifier.fillMaxWidth().aspectRatio(1f)) {
        drawRect(Color.White)
        val px = size.width / grid.width
        for (y in 0..<grid.height) for (x in 0..<grid.width) {
            if (grid[x, y]) drawRect(Color.Black, Offset(x * px, y * px), Size(px + 0.5f, px + 0.5f))
        }
    }
}

@Composable
internal fun cameraReady(): Boolean {
    val context = LocalContext.current
    return context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) &&
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
}

@Composable
@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
internal fun SyncScanner(onRead: (String) -> Unit) {
    val context = LocalContext.current
    val read by rememberUpdatedState(onRead)
    var granted by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var failed by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) permission.launch(Manifest.permission.CAMERA) }
    if (!granted || failed) {
        Text(stringResource(CommonR.string.sync_allowCamera))
        return
    }
    AndroidView(modifier = Modifier.fillMaxWidth().aspectRatio(1f), factory = { ctx ->
        SurfaceView(ctx).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                private var camera: Camera? = null
                private var worker = Executors.newSingleThreadExecutor()

                override fun surfaceCreated(holder: SurfaceHolder) {
                    try {
                        if (worker.isShutdown) worker = Executors.newSingleThreadExecutor()
                        // The default open returns null on tablets with only a front camera.
                        val lens = Camera.open() ?: Camera.open(0)
                        camera = lens
                        lens.setDisplayOrientation(90)
                        val params = lens.parameters
                        if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in params.supportedFocusModes.orEmpty()) {
                            params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                            lens.parameters = params
                        }
                        lens.setPreviewDisplay(holder)
                        lens.startPreview()
                        scan(lens)
                    } catch (_: Exception) { failed = true }
                }

                private fun scan(lens: Camera) {
                    val size = lens.parameters.previewSize
                    lens.setOneShotPreviewCallback { frame, _ ->
                        if (camera !== lens) return@setOneShotPreviewCallback
                        worker.execute {
                            val result = runCatching {
                                val source = PlanarYUVLuminanceSource(frame, size.width, size.height, 0, 0, size.width, size.height, false)
                                QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
                            }.getOrNull()
                            post {
                                if (camera === lens) {
                                    if (result == null) scan(lens) else read(result)
                                }
                            }
                        }
                    }
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    val lens = camera
                    camera = null
                    worker.shutdownNow()
                    lens?.release()
                }
            })
        }
    })
}
