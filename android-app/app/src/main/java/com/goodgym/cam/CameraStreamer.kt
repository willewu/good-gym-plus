package com.goodgym.cam

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * CameraX(ImageAnalysis, YUV_420_888) -> NV21 -> JPEG。
 * 限帧 + 只保留最新帧；JPEG 由调用方送给 MjpegServer。
 */
class CameraStreamer(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onJpeg: (ByteArray) -> Unit,
    private val onInfo: (String) -> Unit
) {
    companion object {
        private const val TAG = "CameraStreamer"
    }

    var targetFps: Int = 20
    var jpegQuality: Int = 60
    var resolution: Size = Size(640, 480)

    private var provider: ProcessCameraProvider? = null
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var lastEmit = 0L

    fun start() {
        val mainHandler = Handler(Looper.getMainLooper())
        val mainExecutor = Executor { command -> mainHandler.post(command) }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                bind(future.get())
            } catch (error: Exception) {
                Log.e(TAG, "camera start failed", error)
                onInfo("相机启动失败: ${error.message}")
            }
        }, mainExecutor)
    }

    fun stop() {
        try { provider?.unbindAll() } catch (_: Exception) {}
        provider = null
    }

    fun shutdown() {
        stop()
        executor.shutdownNow()
    }

    private fun bind(cameraProvider: ProcessCameraProvider) {
        provider = cameraProvider
        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(resolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(executor) { image -> handleFrame(image) }
        cameraProvider.unbindAll()
        cameraProvider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_BACK_CAMERA,
            analysis
        )
        onInfo("相机已启动 ${resolution.width}x${resolution.height} @${targetFps}fps")
    }

    private fun handleFrame(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastEmit < 1000L / targetFps.coerceAtLeast(1)) return
            lastEmit = now
            val jpeg = image.toJpeg(jpegQuality) ?: return
            onJpeg(jpeg)
        } catch (error: Exception) {
            Log.w(TAG, "frame: ${error.message}")
        } finally {
            image.close()
        }
    }

    private fun ImageProxy.toJpeg(quality: Int): ByteArray? {
        val width = width
        val height = height
        val nv21 = ByteArray(width * height * 3 / 2)

        val yPlane = planes[0]
        val yBuffer = yPlane.buffer
        yBuffer.position(0)
        if (yPlane.pixelStride == 1 && yPlane.rowStride == width) {
            yBuffer.get(nv21, 0, width * height)
        } else {
            val row = ByteArray(yPlane.rowStride)
            for (r in 0 until height) {
                yBuffer.position(r * yPlane.rowStride)
                val length = minOf(yPlane.rowStride, yBuffer.remaining())
                yBuffer.get(row, 0, length)
                System.arraycopy(row, 0, nv21, r * width, width)
            }
        }

        // NV21 的色度是 VU 交错
        val uPlane = planes[1]
        val vPlane = planes[2]
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        uBuffer.position(0)
        vBuffer.position(0)
        var pos = width * height
        for (r in 0 until height / 2) {
            for (c in 0 until width / 2) {
                val vIndex = r * vPlane.rowStride + c * vPlane.pixelStride
                val uIndex = r * uPlane.rowStride + c * uPlane.pixelStride
                if (pos < nv21.size) nv21[pos++] = vBuffer.get(vIndex)
                if (pos < nv21.size) nv21[pos++] = uBuffer.get(uIndex)
            }
        }

        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream()
        yuvImage.compressToJpeg(Rect(0, 0, width, height), quality, out)
        return out.toByteArray()
    }
}
