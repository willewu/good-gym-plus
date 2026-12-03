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
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * CameraX(ImageAnalysis, YUV_420_888) -> NV21 -> JPEG。
 * 分辨率/帧率/画质由调用方设置；分辨率必须在 bind 前设置，帧率和画质可随时改。
 * 同时记录"实际交付"的分辨率与实测编码帧率，便于真机调优。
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

    @Volatile var targetFps: Int = 20
    @Volatile var jpegQuality: Int = 60
    var resolution: Size = Size(640, 480)

    /** 由调用方指定用哪颗摄像头（默认后置）；必须在 start() 之前设置 */
    var cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

    /** 相机真正交付的尺寸（首次出帧后才有值） */
    @Volatile var actualSize: Size? = null
        private set

    /** 最近一秒实际编码并送出的帧率 */
    @Volatile var measuredFps: Float = 0f
        private set

    /** 变焦范围与当前值（多摄机型靠它切焦段） */
    @Volatile var maxZoom: Float = 1f
        private set
    @Volatile var zoomRatio: Float = 1f
        private set

    private var camera: Camera? = null
    private var pendingZoom = 1f

    private var provider: ProcessCameraProvider? = null
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var lastEmit = 0L
    private var statsWindowStart = 0L
    private var statsFrames = 0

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
        camera = null
        measuredFps = 0f
    }

    /** 设置变焦倍数；未绑定时先记下，bind 后自动应用 */
    fun setZoom(ratio: Float) {
        pendingZoom = ratio.coerceAtLeast(1f)
        val bound = camera ?: return
        val target = pendingZoom.coerceIn(1f, maxZoom.coerceAtLeast(1f))
        try {
            bound.cameraControl.setZoomRatio(target)
            zoomRatio = target
        } catch (error: Exception) {
            Log.w(TAG, "zoom: ${error.message}")
        }
    }

    fun shutdown() {
        stop()
        executor.shutdownNow()
    }

    private fun bind(cameraProvider: ProcessCameraProvider) {
        provider = cameraProvider
        // setTargetResolution 只是"建议"，小米会把 640x480 变成 1940x1940；
        // 用 ResolutionSelector 同时约束宽高比与具体尺寸才能真正生效
        val ratio = resolution.width.toFloat() / resolution.height
        val aspectStrategy = if (kotlin.math.abs(ratio - 16f / 9f) < 0.05f) {
            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        } else {
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectStrategy)
            .setResolutionStrategy(
                ResolutionStrategy(resolution, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(executor) { image -> handleFrame(image) }
        cameraProvider.unbindAll()
        val bound = cameraProvider.bindToLifecycle(
            lifecycleOwner,
            cameraSelector,
            analysis
        )
        camera = bound
        maxZoom = bound.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f
        if (pendingZoom > 1.01f) {
            try {
                bound.cameraControl.setZoomRatio(pendingZoom.coerceAtMost(maxZoom))
                zoomRatio = pendingZoom.coerceAtMost(maxZoom)
            } catch (error: Exception) {
                Log.w(TAG, "apply zoom: ${error.message}")
            }
        }
        statsWindowStart = SystemClock.elapsedRealtime()
        statsFrames = 0
        onInfo("相机已启动，请求 ${resolution.width}x${resolution.height} @${targetFps}fps q$jpegQuality")
    }

    private fun handleFrame(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            val interval = 1000L / targetFps.coerceAtLeast(1)
            if (now - lastEmit < interval) return
            lastEmit = now

            if (actualSize == null) {
                actualSize = Size(image.width, image.height)
            }
            val jpeg = image.toJpeg(jpegQuality) ?: return
            onJpeg(jpeg)

            statsFrames++
            val elapsed = now - statsWindowStart
            if (elapsed >= 1000) {
                measuredFps = statsFrames * 1000f / elapsed
                statsFrames = 0
                statsWindowStart = now
            }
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
