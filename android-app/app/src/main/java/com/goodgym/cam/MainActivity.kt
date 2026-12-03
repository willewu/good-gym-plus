package com.goodgym.cam

import android.Manifest
import android.app.Activity
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 单页界面：开始/停止推流 + 分辨率/帧率/画质调节（持久化）。
 * 相机绑定在本 Activity 的 lifecycle 上；前台服务只负责保活与通知。
 * 推流中会显示相机"实际交付"的尺寸与实测编码帧率，便于按真机调优。
 */
class MainActivity : Activity(), LifecycleOwner {

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
        private const val PORT = 8080
        private const val PREFS = "goodgym"

        @Volatile
        var stopHook: (() -> Unit)? = null
    }

    private val resolutionOptions = listOf(
        Size(640, 480), Size(960, 540), Size(1280, 720), Size(1920, 1080)
    )
    private val fpsOptions = listOf(10, 15, 20, 25, 30)
    private val qualityMin = 20
    private val qualityMax = 95

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private lateinit var prefs: SharedPreferences
    private lateinit var addressView: TextView
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView
    private lateinit var toggleButton: Button
    private lateinit var resolutionSpinner: Spinner
    private lateinit var fpsSpinner: Spinner
    private lateinit var qualityBar: SeekBar
    private lateinit var qualityLabel: TextView
    private lateinit var cameraSpinner: Spinner
    private lateinit var zoomBar: SeekBar
    private lateinit var zoomLabel: TextView
    private var cameraIds: List<String> = emptyList()
    private var cameraSelectors: List<CameraSelector> = emptyList()

    private var server: MjpegServer? = null
    private var streamer: CameraStreamer? = null
    private var registrar: NsdRegistrar? = null
    private var lastSentFrames = 0L
    private var lastSentAt = 0L
    @Volatile private var deliveredFps = 0f

    @Volatile
    private var streaming = false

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
        }
        layout.addView(addressView)

        layout.addView(TextView(this).apply {
            text = "手机与电脑必须连接同一个 WiFi。设置只在停止状态下可改，修改后点「开始推流」生效。"
            textSize = 13f
        })

        cameraSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_item,
                mutableListOf("扫描摄像头…")
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            isEnabled = false
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    if (position in cameraIds.indices) {
                        prefs.edit().putString("camera_id", cameraIds[position]).apply()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        layout.addView(labelRow("摄像头", cameraSpinner))

        resolutionSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_item,
                resolutionOptions.map { "${it.width}x${it.height}" }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(prefs.getInt("res_index", 0).coerceIn(0, resolutionOptions.lastIndex))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    prefs.edit().putInt("res_index", position).apply()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        layout.addView(labelRow("分辨率", resolutionSpinner))

        fpsSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_item,
                fpsOptions.map { "$it fps" }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(prefs.getInt("fps_index", 2).coerceIn(0, fpsOptions.lastIndex))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    prefs.edit().putInt("fps_index", position).apply()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        layout.addView(labelRow("帧率", fpsSpinner))

        val qualityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        qualityRow.addView(TextView(this).apply {
            text = "画质"
            textSize = 15f
        })
        qualityBar = SeekBar(this).apply {
            max = qualityMax - qualityMin
            progress = (prefs.getInt("quality", 60) - qualityMin).coerceIn(0, qualityMax - qualityMin)
        }
        qualityLabel = TextView(this).apply {
            text = "${qualityMin + qualityBar.progress}"
            textSize = 15f
            setPadding(dp(8), 0, 0, 0)
        }
        qualityBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val quality = qualityMin + progress
                qualityLabel.text = "$quality"
                prefs.edit().putInt("quality", quality).apply()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        qualityRow.addView(qualityBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        qualityRow.addView(qualityLabel)
        layout.addView(qualityRow)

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

        // 变焦：多摄机型内部切焦段靠 zoom，推流中可实时调
        val zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(8))
        }
        zoomRow.addView(TextView(this).apply {
            text = "变焦"
            textSize = 15f
        })
        zoomBar = SeekBar(this).apply {
            max = 100
            progress = 0
            isEnabled = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val camera = streamer ?: return
                    if (!fromUser) return
                    val target = zoomForProgress(progress, camera.maxZoom)
                    camera.setZoom(target)
                    zoomLabel.text = String.format(Locale.US, "%.1fx", target)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        zoomLabel = TextView(this).apply {
            text = "1.0x"
            textSize = 15f
            setPadding(dp(8), 0, 0, 0)
        }
        zoomRow.addView(zoomBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        zoomRow.addView(zoomLabel)
        layout.addView(zoomRow)

        toggleButton = Button(this).apply {
            text = "开始推流"
            setOnClickListener { if (streaming) stopStreaming() else startStreaming() }
        }
        layout.addView(toggleButton)

        setContentView(layout)
    }

    private fun labelRow(label: String, control: Spinner): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 15f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(control, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
        }

    private fun loadCameraList() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                populateCameras(future.get())
            } catch (error: Exception) {
                statusView.text = "枚举摄像头失败: ${error.message}"
            }
        }, Executor { command -> runOnUiThread(command) })
    }

    /** 列出所有逻辑摄像头；先按传感器尺寸把物理焦距换算成 35mm 等效，再分类型 */
    private fun populateCameras(provider: ProcessCameraProvider) {
        class Entry(val id: String, val facing: Int, val equiv: Double, val label: String, val selector: CameraSelector)
        val entries = mutableListOf<Entry>()
        for (info in provider.availableCameraInfos) {
            try {
                val camera2 = Camera2CameraInfo.from(info)
                val id = camera2.cameraId
                // Camera2CameraInfo 只暴露单键查询；物理镜头 ID 要从 CameraManager 取
                val manager = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                val characteristics = manager.getCameraCharacteristics(id)
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                    ?: CameraCharacteristics.LENS_FACING_BACK
                val focals = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?: FloatArray(0)
                val sensor = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val focal = focals.minOrNull() ?: 0f

                // 35mm 等效焦距 = 物理焦距 × 43.266 / 传感器对角线(mm)
                val equiv = if (sensor != null && focal > 0f) {
                    val diagonal = sqrt(
                        sensor.width.toDouble() * sensor.width + sensor.height.toDouble() * sensor.height
                    )
                    if (diagonal > 1.0) focal * 43.266 / diagonal else 0.0
                } else 0.0

                val kind = when {
                    equiv <= 0.0 -> "摄像头"
                    equiv < 20.0 -> "超广角"
                    equiv < 35.0 -> "广角"
                    equiv < 55.0 -> "标准"
                    else -> "长焦"
                }
                val equivText = if (equiv > 0.0) String.format(Locale.US, "%.0fmm", equiv) else "--"

                // 逻辑多摄：一颗逻辑摄像头内部可能包含多颗物理镜头
                val physicalCount = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        characteristics.physicalCameraIds.size
                    } else 1
                } catch (error: Exception) {
                    1
                }
                val subText = if (physicalCount > 1) "·内含${physicalCount}镜" else ""

                val facingText = if (facing == CameraCharacteristics.LENS_FACING_FRONT) "前置" else "后置"
                val selector = CameraSelector.Builder().addCameraFilter { infos ->
                    infos.filter { candidate -> Camera2CameraInfo.from(candidate).cameraId == id }
                }.build()
                entries.add(Entry(id, facing, equiv, "$facingText·$kind $equivText$subText", selector))
            } catch (error: Exception) {
                android.util.Log.w("MainActivity", "skip camera: ${error.message}")
            }
        }
        entries.sortWith(compareBy({ it.facing != CameraCharacteristics.LENS_FACING_BACK }, { it.equiv }))
        cameraIds = entries.map { it.id }
        cameraSelectors = entries.map { it.selector }
        val labels = entries.map { it.label }
        (cameraSpinner.adapter as ArrayAdapter<String>).apply {
            clear()
            addAll(labels)
        }
        cameraSpinner.isEnabled = !streaming && labels.isNotEmpty()
        if (labels.isNotEmpty()) {
            val saved = prefs.getString("camera_id", null)
            val index = cameraIds.indexOf(saved).takeIf { it >= 0 } ?: 0
            cameraSpinner.setSelection(index, false)
            statusView.text = "找到 ${labels.size} 个摄像头"
        }
    }

    /** 滑杆 0~100 映射到 1x~maxZoom（对数，低倍端更细） */
    private fun zoomForProgress(progress: Int, maxZoom: Float): Float {
        if (maxZoom <= 1.05f) return 1f
        val t = progress.coerceIn(0, 100) / 100.0
        return exp(ln(maxZoom.toDouble()) * t).toFloat()
    }

    private fun setSettingsEnabled(enabled: Boolean) {
        resolutionSpinner.isEnabled = enabled
        fpsSpinner.isEnabled = enabled
        qualityBar.isEnabled = enabled
        cameraSpinner.isEnabled = enabled && cameraIds.isNotEmpty()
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
        val resolution = resolutionOptions[resolutionSpinner.selectedItemPosition]
        val fps = fpsOptions[fpsSpinner.selectedItemPosition]
        val quality = qualityMin + qualityBar.progress
        val cameraSelector = cameraSelectors.getOrNull(cameraSpinner.selectedItemPosition)
            ?: CameraSelector.DEFAULT_BACK_CAMERA

        val mjpeg = MjpegServer(PORT) { remote -> SubnetGuard.isSameSubnet(this, remote) }
        mjpeg.statusJson =
            """{"device":"$deviceName","version":1,"requested":"${resolution.width}x${resolution.height}","fps":$fps,"quality":$quality,"port":$PORT}"""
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
        zoomBar.progress = 0
        zoomLabel.text = "1.0x"
        lastSentFrames = 0L
        lastSentAt = 0L
        deliveredFps = 0f
        camera.start()
        streamer = camera

        val nsd = NsdRegistrar(this)
        nsd.register(deviceName, PORT, "${resolution.width}x${resolution.height}")
        registrar = nsd

        StreamForegroundService.start(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        streaming = true
        setSettingsEnabled(false)
        toggleButton.text = "停止推流"
        addressView.text = "http://$ip:$PORT/video"
        statusView.text = "推流中（请求 ${resolution.width}x${resolution.height} @${fps}fps q$quality）"
        statsView.text = "等待首帧…"
        statsHandler.postDelayed(statsTick, 1000)
    }

    private fun updateStats() {
        val camera = streamer ?: return
        zoomBar.isEnabled = camera.maxZoom > 1.05f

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
                """{"device":"%s","version":1,"actual":"%dx%d","fps":%.1f,"quality":%d,"port":%d}""",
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
        setSettingsEnabled(true)
        zoomBar.isEnabled = false
        zoomBar.progress = 0
        zoomLabel.text = "1.0x"
        toggleButton.text = "开始推流"
        addressView.text = "未开始"
        statusView.text = "已停止"
        statsView.text = ""
    }
}
