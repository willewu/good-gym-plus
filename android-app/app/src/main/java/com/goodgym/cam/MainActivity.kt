package com.goodgym.cam

import android.Manifest
import android.app.Activity
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.exp
import kotlin.math.ln

/**
 * 推流页控制器：生命周期、相机/HTTP 服务与统计。
 * 设置控件在 StreamSettingsPanel，更新流程在 UpdateCenter，相机枚举在 CameraCatalog。
 * 推流契约是"仅前台"：相机与 HTTP 服务都由 Activity 持有，进入后台即停止；
 * 前台服务只负责通知和快捷停止，避免出现"通知还在、画面没了"的假推流。
 */
class MainActivity : Activity(), LifecycleOwner {

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
        private const val PORT = 8080
        private const val PREFS = "goodgym"

        @Volatile
        var stopHook: (() -> Unit)? = null
    }

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private lateinit var prefs: SharedPreferences
    private lateinit var addressView: TextView
    private lateinit var pinView: TextView
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView
    private lateinit var toggleButton: Button
    private lateinit var settingsPanel: StreamSettingsPanel
    private lateinit var updateCenter: UpdateCenter

    private var server: MjpegServer? = null
    private var streamer: CameraStreamer? = null
    private var registrar: NsdRegistrar? = null
    private var lastSentFrames = 0L
    private var lastSentAt = 0L
    @Volatile private var deliveredFps = 0f

    @Volatile
    private var streaming = false

    private val secureRandom = SecureRandom()
    private val statsHandler = Handler(Looper.getMainLooper())
    private val statsTick = object : Runnable {
        override fun run() {
            updateStats()
            if (streaming) statsHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        buildUi()
        loadCameraList()
        stopHook = { runOnUiThread { if (streaming) stopStreaming() } }
        ensurePermissions()

        // 调试钩子：仅 debuggable 包生效，方便 adb 无接触启动
        //   adb shell am start -n com.goodgym.cam/.MainActivity --ez autostart true
        val debuggable = (applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable && intent?.getBooleanExtra("autostart", false) == true) {
            toggleButton.post { if (!streaming) startStreaming() }
        }
        if (debuggable && intent?.getBooleanExtra("check_update", false) == true) {
            toggleButton.post { updateCenter.checkUpdates() }
        }
        if (debuggable && intent?.getBooleanExtra("test_install", false) == true) {
            toggleButton.post { updateCenter.testInstallCached() }
        }
    }

    override fun onStart() {
        super.onStart()
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    override fun onResume() {
        super.onResume()
        updateCenter.onResume()
    }

    override fun onStop() {
        // CameraX 会在 ON_STOP 解绑相机；与其留下"通知在推流、实际没画面"，
        // 不如显式停止，把"仅前台"的契约做实。
        if (streaming) {
            stopStreaming()
            statusView.text = "已停止推流：App 进入后台。推流仅在前台运行，回到 App 重新开始即可"
        }
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        super.onStop()
    }

    override fun onDestroy() {
        updateCenter.onDestroy()
        stopStreaming()
        statsHandler.removeCallbacks(statsTick)
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        stopHook = null
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(40), dp(24), dp(24))
        }

        layout.addView(TextView(this).apply {
            text = "GoodGYM Cam"
            textSize = 24f
        })

        addressView = TextView(this).apply {
            text = "未开始"
            textSize = 22f
            setPadding(0, dp(16), 0, dp(6))
            setTextIsSelectable(true)
        }
        layout.addView(addressView)

        pinView = TextView(this).apply {
            textSize = 30f
            setPadding(0, 0, 0, dp(6))
            setTextIsSelectable(true)
            visibility = android.view.View.GONE
        }
        layout.addView(pinView)

        layout.addView(TextView(this).apply {
            text = "手机与电脑必须连接同一个 WiFi。设置只在停止状态下可改，修改后点「开始推流」生效。"
            textSize = 13f
        })

        settingsPanel = StreamSettingsPanel(this, prefs) { progress ->
            val camera = streamer
            if (camera != null) {
                val target = zoomForProgress(progress, camera.maxZoom)
                camera.setZoom(target)
                settingsPanel.setZoomText(String.format(Locale.US, "%.1fx", target))
            }
        }
        layout.addView(settingsPanel)

        statusView = TextView(this).apply {
            text = ""
            textSize = 14f
            setPadding(0, dp(10), 0, dp(4))
        }
        layout.addView(statusView)

        statsView = TextView(this).apply {
            text = ""
            textSize = 13f
            setPadding(0, 0, 0, dp(10))
        }
        layout.addView(statsView)

        toggleButton = Button(this).apply {
            text = "开始推流"
            setOnClickListener { if (streaming) stopStreaming() else startStreaming() }
        }
        layout.addView(toggleButton)

        updateCenter = UpdateCenter(
            activity = this,
            statusSink = { message -> statusView.text = message },
            isStreaming = { streaming },
        )
        layout.addView(updateCenter.row)

        setContentView(layout)
    }

    private fun loadCameraList() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val entries = CameraCatalog.enumerate(this, future.get())
                settingsPanel.setCameras(entries)
                if (entries.isNotEmpty()) {
                    statusView.text = "找到 ${entries.size} 个摄像头"
                }
            } catch (error: Exception) {
                statusView.text = "枚举摄像头失败: ${error.message}"
            }
        }, Executor { command -> runOnUiThread(command) })
    }

    /** 滑杆 0~100 映射到 1x~maxZoom（对数，低倍端更细） */
    private fun zoomForProgress(progress: Int, maxZoom: Float): Float {
        if (maxZoom <= 1.05f) return 1f
        val t = progress.coerceIn(0, 100) / 100.0
        return exp(ln(maxZoom.toDouble()) * t).toFloat()
    }

    private fun ensurePermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.CAMERA
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) {
            val granted = checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            statusView.text = if (granted) "权限就绪，点「开始推流」" else "相机权限被拒绝，无法推流"
        }
    }

    private fun startStreaming() {
        if (streaming) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            statusView.text = "缺少相机权限"
            ensurePermissions()
            return
        }
        val wifi = SubnetGuard.wifiIpv4(this)
        if (wifi == null) {
            statusView.text = "没有可用的 WiFi 局域网地址。请先连接 WiFi（移动数据下无法被电脑发现）"
            return
        }

        val ip = wifi.first.hostAddress ?: return
        val deviceName = "GoodGYM-" + (Build.MODEL ?: "phone").replace(' ', '-')
        val resolution = settingsPanel.selectedResolution()
        val fps = settingsPanel.selectedFps()
        val quality = settingsPanel.selectedQuality()
        val cameraSelector = settingsPanel.selectedSelector()
        // 每次开始推流生成一次性访问码；手机屏幕可见，电脑端连接时输入
        val accessCode = debugAccessCode() ?: newAccessCode()

        val mjpeg = MjpegServer(PORT, accessCode) { remote ->
            SubnetGuard.isSameSubnet(this, remote)
        }
        mjpeg.statusJson =
            """{"device":"$deviceName","version":1,"auth":1,"requested":"${resolution.width}x${resolution.height}","fps":$fps,"quality":$quality,"port":$PORT}"""
        mjpeg.start()
        server = mjpeg

        val camera = CameraStreamer(
            context = this,
            lifecycleOwner = this,
            onJpeg = { jpeg -> mjpeg.submitFrame(jpeg) },
            onInfo = { message -> runOnUiThread { statusView.text = message } }
        )
        camera.resolution = resolution
        camera.targetFps = fps
        camera.jpegQuality = quality
        camera.cameraSelector = cameraSelector
        camera.setZoom(1f)
        settingsPanel.resetZoom()
        lastSentFrames = 0L
        lastSentAt = 0L
        deliveredFps = 0f
        camera.start()
        streamer = camera

        val nsd = NsdRegistrar(this)
        nsd.register(
            deviceName, PORT, "${resolution.width}x${resolution.height}",
            authRequired = true,
        )
        registrar = nsd

        StreamForegroundService.start(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        streaming = true
        settingsPanel.setSettingsEnabled(false)
        toggleButton.text = "停止推流"
        addressView.text = "http://$ip:$PORT/video"
        pinView.text = "访问码 $accessCode"
        pinView.visibility = android.view.View.VISIBLE
        statusView.text = "推流中，电脑连接时输入上方访问码（请求 ${resolution.width}x${resolution.height} @${fps}fps q$quality）"
        statsView.text = "等待首帧…"
        statsHandler.postDelayed(statsTick, 1000)
    }

    private fun updateStats() {
        val camera = streamer ?: return
        settingsPanel.setZoomEnabled(camera.maxZoom > 1.05f)

        // 真正送到客户端的帧率（与编码帧率区分，能暴露带宽/背压瓶颈）
        val sent = server?.sentFrames() ?: 0L
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastSentAt > 0L) {
            val seconds = (now - lastSentAt) / 1000f
            if (seconds > 0.2f) deliveredFps = (sent - lastSentFrames) / seconds
        }
        lastSentAt = now
        lastSentFrames = sent

        val size = camera.actualSize
        if (size == null) {
            statsView.text = "等待首帧…"
            return
        }
        val clients = server?.clientCount ?: 0
        val sentText = if (clients <= 0) "-- (无客户端)" else String.format(Locale.US, "%.1f", deliveredFps)
        statsView.text = String.format(
            Locale.US,
            "实际 %dx%d · 编码 %.1f fps · 发送 %s · q%d · %.1fx",
            size.width, size.height, camera.measuredFps, sentText,
            camera.jpegQuality, camera.zoomRatio
        )
        server?.let { owner ->
            owner.statusJson = String.format(
                Locale.US,
                """{"device":"%s","version":1,"auth":1,"actual":"%dx%d","fps":%.1f,"quality":%d,"port":%d}""",
                "GoodGYM-" + (Build.MODEL ?: "phone").replace(' ', '-'),
                size.width, size.height, camera.measuredFps, camera.jpegQuality, PORT
            )
        }
    }

    private fun stopStreaming() {
        if (!streaming && server == null) return
        streaming = false
        statsHandler.removeCallbacks(statsTick)
        try { registrar?.unregister() } catch (_: Exception) {}
        registrar = null
        try { streamer?.shutdown() } catch (_: Exception) {}
        streamer = null
        try { server?.stop() } catch (_: Exception) {}
        server = null
        StreamForegroundService.stop(this)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settingsPanel.setSettingsEnabled(true)
        settingsPanel.setZoomEnabled(false)
        settingsPanel.resetZoom()
        toggleButton.text = "开始推流"
        addressView.text = "未开始"
        pinView.text = ""
        pinView.visibility = android.view.View.GONE
        statusView.text = "已停止"
        statsView.text = ""
    }

    /** 每次推流一条一次性访问码；调试包可用 --es access_code 固定，便于自动化测试 */
    private fun newAccessCode(): String =
        (secureRandom.nextInt(900000) + 100000).toString()

    private fun debugAccessCode(): String? {
        val debuggable = (applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return null
        return intent?.getStringExtra("access_code")
            ?.takeIf { it.matches(Regex("\\d{4,8}")) }
    }
}
