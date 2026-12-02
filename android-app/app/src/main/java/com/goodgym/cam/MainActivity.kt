package com.goodgym.cam

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

/**
 * 单页界面：开始/停止推流，显示 http://ip:port/video 供电脑连接。
 * 相机绑定在本 Activity 的 lifecycle 上；前台服务只负责保活与通知。
 */
class MainActivity : Activity(), LifecycleOwner {

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
        private const val PORT = 8080

        @Volatile
        var stopHook: (() -> Unit)? = null
    }

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private lateinit var statusView: TextView
    private lateinit var addressView: TextView
    private lateinit var toggleButton: Button

    private var server: MjpegServer? = null
    private var streamer: CameraStreamer? = null
    private var registrar: NsdRegistrar? = null

    @Volatile
    private var streaming = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        buildUi()
        stopHook = { runOnUiThread { if (streaming) stopStreaming() } }
        ensurePermissions()
    }

    override fun onStart() {
        super.onStart()
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    override fun onStop() {
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        super.onStop()
    }

    override fun onDestroy() {
        stopStreaming()
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        stopHook = null
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }
        val title = TextView(this).apply {
            text = "GoodGYM Cam"
            textSize = 26f
        }
        addressView = TextView(this).apply {
            text = "未开始"
            textSize = 26f
            setPadding(0, dp(24), 0, dp(8))
        }
        val hint = TextView(this).apply {
            text = "手机与电脑必须连接同一个 WiFi。\n开始后，在电脑端 Good-GYM 的「工具 → 连接手机摄像头」里点选本机，或手动输入下面显示的地址。"
            textSize = 14f
        }
        statusView = TextView(this).apply {
            text = ""
            textSize = 14f
            setPadding(0, dp(16), 0, dp(16))
        }
        toggleButton = Button(this).apply {
            text = "开始推流"
            setOnClickListener { if (streaming) stopStreaming() else startStreaming() }
        }
        layout.addView(title)
        layout.addView(addressView)
        layout.addView(hint)
        layout.addView(statusView)
        layout.addView(toggleButton)
        setContentView(layout)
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
            val cameraGranted = checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            statusView.text = if (cameraGranted) "权限就绪，点「开始推流」" else "相机权限被拒绝，无法推流"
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

        val mjpeg = MjpegServer(PORT) { remote -> SubnetGuard.isSameSubnet(this, remote) }
        mjpeg.statusJson =
            """{"device":"$deviceName","version":1,"resolution":"640x480","fps":20,"port":$PORT}"""
        mjpeg.start()
        server = mjpeg

        val camera = CameraStreamer(
            context = this,
            lifecycleOwner = this,
            onJpeg = { jpeg -> mjpeg.submitFrame(jpeg) },
            onInfo = { message -> runOnUiThread { statusView.text = message } }
        )
        camera.start()
        streamer = camera

        val nsd = NsdRegistrar(this)
        nsd.register(deviceName, PORT, "640x480")
        registrar = nsd

        StreamForegroundService.start(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        streaming = true
        toggleButton.text = "停止推流"
        addressView.text = "http://$ip:$PORT/video"
        statusView.text = "推流中。旋转手机后请停止再开始一次，以更新画面方向。"
    }

    private fun stopStreaming() {
        if (!streaming && server == null) return
        streaming = false
        try { registrar?.unregister() } catch (_: Exception) {}
        registrar = null
        try { streamer?.shutdown() } catch (_: Exception) {}
        streamer = null
        try { server?.stop() } catch (_: Exception) {}
        server = null
        StreamForegroundService.stop(this)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        toggleButton.text = "开始推流"
        addressView.text = "未开始"
        statusView.text = "已停止"
    }
}
