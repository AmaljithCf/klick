package app.klick.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.concurrent.atomic.AtomicBoolean

/** Renders an invite code as a QR bitmap in Klick's own colours. */
fun encodeQrBitmap(
    text: String,
    sizePx: Int,
    dark: Int = AndroidColor.rgb(16, 23, 20),
    light: Int = AndroidColor.rgb(243, 240, 230)
): Bitmap? {
    return try {
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            val off = y * matrix.width
            for (x in 0 until matrix.width) pixels[off + x] = if (matrix[x, y]) dark else light
        }
        Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    } catch (_: Exception) {
        null
    }
}

/** Full-screen camera scanner that finds a QR code and hands back its text once. */
@Composable
fun QrScannerDialog(onDecoded: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val fired = remember { AtomicBoolean(false) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(AndroidColor.BLACK))
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    QrCameraView(ctx) { text ->
                        if (fired.compareAndSet(false, true)) onDecoded(text)
                    }
                }
            )
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 56.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Scan a Klick QR code", color = RadioColors.Cream, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Text("Hold the other phone's code inside the square", color = RadioColors.Cream.copy(alpha = 0.75f), fontSize = 12.sp)
            }
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(250.dp)
                    .border(2.dp, RadioColors.Lime, RoundedCornerShape(20.dp))
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 40.dp)
            ) {
                Text("Close", color = RadioColors.Cream, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@SuppressLint("ViewConstructor")
private class QrCameraView(context: Context, private val onDecoded: (String) -> Unit) :
    TextureView(context), TextureView.SurfaceTextureListener {

    private val thread = HandlerThread("KlickQrCamera").apply { start() }
    private val handler = Handler(thread.looper)
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var sensorOrientation = 90
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    @Volatile private var gotResult = false
    @Volatile private var released = false

    init {
        surfaceTextureListener = this
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        openCamera()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        closeCamera()
        return true
    }
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val cm = manager ?: return
        handler.post {
            try {
                val id = cm.cameraIdList.firstOrNull { cid ->
                    cm.getCameraCharacteristics(cid).get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                } ?: cm.cameraIdList.firstOrNull() ?: return@post
                val chars = cm.getCameraCharacteristics(id)
                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                lensFacing = chars.get(CameraCharacteristics.LENS_FACING) ?: lensFacing
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val size = map?.getOutputSizes(ImageFormat.YUV_420_888)
                    ?.filter { it.width * it.height <= 1920 * 1080 }
                    ?.maxByOrNull { it.width * it.height }
                    ?: Size(1280, 720)
                val ir = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
                reader = ir
                surfaceTexture?.setDefaultBufferSize(size.width, size.height)
                ir.setOnImageAvailableListener({ r ->
                    val img = try { r.acquireLatestImage() } catch (_: Exception) { null }
                        ?: return@setOnImageAvailableListener
                    try {
                        if (!gotResult && !released) {
                            val text = decodeFromImage(img)
                            if (text != null) {
                                gotResult = true
                                post { onDecoded(text) }
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        try { img.close() } catch (_: Exception) {}
                    }
                }, handler)

                val callback = object : CameraDevice.StateCallback() {
                    override fun onOpened(cam: CameraDevice) {
                        if (released) {
                            cam.close()
                            return
                        }
                        camera = cam
                        try {
                            val st = surfaceTexture ?: return
                            val previewSurface = Surface(st)
                            val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(previewSurface)
                                addTarget(ir.surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }
                            @Suppress("DEPRECATION")
                            cam.createCaptureSession(
                                listOf(previewSurface, ir.surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(s: CameraCaptureSession) {
                                        if (released) {
                                            try { s.close() } catch (_: Exception) {}
                                            return
                                        }
                                        session = s
                                        try {
                                            s.setRepeatingRequest(request.build(), null, handler)
                                        } catch (e: Exception) {
                                            android.util.Log.w("Klick", "qr_camera_request_err=${e.message}")
                                        }
                                    }
                                    override fun onConfigureFailed(s: CameraCaptureSession) {
                                        android.util.Log.w("Klick", "qr_camera_configure_failed")
                                    }
                                },
                                handler
                            )
                        } catch (e: Exception) {
                            android.util.Log.w("Klick", "qr_camera_session_err=${e.message}")
                        }
                    }
                    override fun onDisconnected(cam: CameraDevice) { cam.close() }
                    override fun onError(cam: CameraDevice, error: Int) {
                        android.util.Log.w("Klick", "qr_camera_error=$error")
                        cam.close()
                    }
                }
                cm.openCamera(id, callback, handler)
            } catch (e: Exception) {
                android.util.Log.w("Klick", "qr_camera_open_err=${e.message}")
            }
        }
    }

    private fun decodeFromImage(img: android.media.Image): String? {
        val plane = img.planes.firstOrNull() ?: return null
        val w = img.width
        val h = img.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buf = plane.buffer
        val limit = buf.limit()
        val luma = ByteArray(w * h)
        if (pixelStride == 1) {
            for (y in 0 until h) {
                val off = y * rowStride
                if (off >= limit) break
                buf.position(off)
                buf.get(luma, y * w, minOf(w, limit - off))
            }
        } else {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val idx = y * rowStride + x * pixelStride
                    if (idx < limit) luma[y * w + x] = buf.get(idx)
                }
            }
        }
        @Suppress("DEPRECATION")
        val displayRot = display?.rotation ?: Surface.ROTATION_0
        val displayDeg = when (displayRot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val rotation = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + displayDeg) % 360
        } else {
            (sensorOrientation - displayDeg + 360) % 360
        }
        return decodeQrLuma(luma, w, h, rotation)
    }

    private fun closeCamera() {
        released = true
        handler.post {
            try { session?.close() } catch (_: Exception) {}
            session = null
            try { camera?.close() } catch (_: Exception) {}
            camera = null
            try { reader?.close() } catch (_: Exception) {}
            reader = null
        }
    }

    override fun onDetachedFromWindow() {
        closeCamera()
        super.onDetachedFromWindow()
        handler.post { thread.quitSafely() }
    }
}

private fun decodeQrLuma(luma: ByteArray, w: Int, h: Int, rotationDegrees: Int): String? {
    val (data, dw, dh) = rotateLuma(luma, w, h, rotationDegrees)
    val source = PlanarYUVLuminanceSource(data, dw, dh, 0, 0, dw, dh, false)
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true
    )
    return try {
        MultiFormatReader().decode(bitmap, hints)?.text
    } catch (_: Exception) {
        null
    }
}

private fun rotateLuma(src: ByteArray, w: Int, h: Int, degrees: Int): Triple<ByteArray, Int, Int> {
    return when (((degrees % 360) + 360) % 360) {
        90 -> {
            val out = ByteArray(w * h)
            for (y in 0 until w) {
                val rowOff = y * h
                for (x in 0 until h) {
                    out[rowOff + x] = src[(h - 1 - x) * w + y]
                }
            }
            Triple(out, h, w)
        }
        180 -> {
            val out = ByteArray(w * h)
            for (i in 0 until w * h) out[i] = src[w * h - 1 - i]
            Triple(out, w, h)
        }
        270 -> {
            val out = ByteArray(w * h)
            for (y in 0 until w) {
                val rowOff = y * h
                for (x in 0 until h) {
                    out[rowOff + x] = src[x * w + (w - 1 - y)]
                }
            }
            Triple(out, h, w)
        }
        else -> Triple(src, w, h)
    }
}
