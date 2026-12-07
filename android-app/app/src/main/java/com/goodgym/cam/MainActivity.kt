package com.goodgym.cam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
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
import android.widget.Toast
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 单页界面：开始/停止推流 + 分辨率/帧率/画质调节（持久化）。
 * 推流契约是"仅前台"：相机与 HTTP 服务都由 Activity 持有，进入后台即停止；
 * 前台服务只负责通知和快捷停止，避免出现"通知还在、画面没了"的假推流。
 * 推流中会显示相机"实际交付"的尺寸与实测编码帧率，便于按真机调优。
 */
class MainActivity : Activity(), LifecycleOwner {

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
        private const val PORT = 8080
        private const val PREFS = "goodgym"

        /** 更新清单（GitHub Contents API；raw 域名在国内常被干扰） */
        private const val MANIFEST_URL =
            "https://api.github.com/repos/willewu/goodgym-cam-releases/contents/update_manifest.json"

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
    private lateinit var pinView: TextView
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
    private lateinit var updateButton: Button
    private lateinit var versionView: TextView
    private var activeDownload: UpdateManager.DownloadTask? = null
    private var downloadCancelledByUser = false
    private var pendingApk: java.io.File? = null
    private var waitingForInstallPermission = false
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
            updateButton.post { checkUpdates() }
        }
        if (debuggable && intent?.getBooleanExtra("test_install", false) == true) {
            toggleButton.post { testInstallCached() }
        }
    }

    override fun onStart() {
        super.onStart()
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    override fun onResume() {
        super.onResume()
        // 从"安装未知应用"设置页返回：更新包已下载好，直接提示继续安装，不再重新下载
        if (waitingForInstallPermission && pendingApk?.exists() == true) {
            waitingForInstallPermission = false
            promptInstallPending()
        }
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
        activeDownload?.cancel()
        activeDownload = null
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

        // 应用内更新（照看房记录/拾光日记的清单约定）
        val updateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        versionView = TextView(this).apply {
            text = "v${versionName()}（${versionCode()}）"
            textSize = 13f
        }
        updateButton = Button(this).apply {
            text = "检查更新"
            setOnClickListener { checkUpdates() }
        }
        updateRow.addView(versionView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        updateRow.addView(updateButton)
        layout.addView(updateRow)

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
        zoomBar.progress = 0
        zoomLabel.text = "1.0x"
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
        setSettingsEnabled(false)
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
                """{"device":"%s","version":1,"auth":1,"actual":"%dx%d","fps":%.1f,"quality":%d,"port":%d}""",
                "GoodGYM-" + (Build.MODEL ?: "phone").replace(' ', '-'),
                size.width, size.height, camera.measuredFps, camera.jpegQuality, PORT
            )
        }
    }

    // ---- 应用内更新 ----

    private fun versionCode(): Int = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION") info.versionCode
        }
    } catch (error: Exception) {
        0
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (error: Exception) {
        "?"
    }

    private fun checkUpdates() {
        updateButton.isEnabled = false
        updateButton.text = "检查中…"
        UpdateManager.check(MANIFEST_URL, versionCode()) { result ->
            updateButton.isEnabled = true
            updateButton.text = "检查更新"
            android.util.Log.i("UpdateCheck", when (result) {
                is UpdateManager.CheckResult.Available ->
                    "available code=${result.manifest.versionCode} name=${result.manifest.versionName}"
                UpdateManager.CheckResult.UpToDate -> "up-to-date current=${versionCode()}"
                is UpdateManager.CheckResult.Error -> "error ${result.message}"
            })
            when (result) {
                is UpdateManager.CheckResult.Available -> showUpdateDialog(result.manifest)
                UpdateManager.CheckResult.UpToDate -> AlertDialog.Builder(this)
                    .setTitle("检查更新")
                    .setMessage("当前已是最新版本 v${versionName()}（${versionCode()}）")
                    .setPositiveButton("好", null)
                    .show()
                is UpdateManager.CheckResult.Error -> AlertDialog.Builder(this)
                    .setTitle("检查更新")
                    .setMessage(result.message)
                    .setPositiveButton("好", null)
                    .show()
            }
        }
    }

    private fun showUpdateDialog(manifest: UpdateManager.Manifest) {
        val suffix = if (streaming) "\n\n（更新会中断当前推流）" else ""
        AlertDialog.Builder(this)
            .setTitle("发现新版本 v${manifest.versionName}（${manifest.versionCode}）")
            .setMessage(manifest.changelog.ifBlank { "建议更新到最新版本。" } + suffix)
            .setPositiveButton("下载并安装") { _, _ -> downloadUpdate(manifest) }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun downloadUpdate(manifest: UpdateManager.Manifest) {
        downloadCancelledByUser = false
        var task: UpdateManager.DownloadTask? = null
        val progress = ProgressDialog(this).apply {
            setTitle("正在下载更新")
            setMessage("准备中…")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setMax(100)
            setCancelable(true)
            setOnCancelListener {
                downloadCancelledByUser = true
                task?.cancel()
            }
            show()
        }
        val urls = listOf(manifest.apkUrl) + manifest.mirrors
        task = UpdateManager.download(
            context = this,
            urls = urls,
            expectedSha256 = manifest.sha256,
            onProgress = { percent, speedBps ->
                if (percent >= 0) progress.progress = percent
                val speed = speedBps / 1024.0 / 1024.0
                progress.setMessage(
                    String.format(Locale.US, "%.1f MB/s", speed) +
                        if (percent >= 0) " · $percent%" else ""
                )
            },
            onDone = { file, error ->
                activeDownload = null
                // 下载线程可能在 Activity 已销毁后才回调，别碰已失效的窗口
                if (!isFinishing && !isDestroyed) {
                    progress.dismiss()
                    if (downloadCancelledByUser) {
                        statusView.text = "已取消更新"
                    } else if (file == null) {
                        AlertDialog.Builder(this)
                            .setTitle("下载失败")
                            .setMessage(error ?: "请稍后重试")
                            .setPositiveButton("好", null)
                            .show()
                    } else {
                        pendingApk = file
                        when (UpdateManager.install(this, file)) {
                            UpdateManager.InstallResult.STARTED -> Unit
                            UpdateManager.InstallResult.NEEDS_PERMISSION -> {
                                waitingForInstallPermission = true
                                Toast.makeText(
                                    this,
                                    "已打开设置，请允许安装未知应用；返回后会提示继续安装",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                            UpdateManager.InstallResult.FAILED -> {
                                pendingApk = null
                                AlertDialog.Builder(this)
                                    .setTitle("无法安装")
                                    .setMessage("无法调起系统安装器，请稍后重试")
                                    .setPositiveButton("好", null)
                                    .show()
                            }
                        }
                    }
                }
            }
        )
        activeDownload = task
    }

    /** 从安装权限设置页返回后，用已下载并校验过的更新包继续安装 */
    private fun promptInstallPending() {
        val apk = pendingApk ?: return
        if (!apk.exists()) {
            pendingApk = null
            AlertDialog.Builder(this)
                .setTitle("更新包不可用")
                .setMessage("更新包已被清理，请重新检查更新")
                .setPositiveButton("好", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("继续安装")
            .setMessage("更新包已下载完成，是否现在安装？")
            .setPositiveButton("继续安装") { _, _ ->
                when (UpdateManager.install(this, apk)) {
                    UpdateManager.InstallResult.STARTED -> pendingApk = null
                    UpdateManager.InstallResult.NEEDS_PERMISSION -> {
                        waitingForInstallPermission = true
                        Toast.makeText(
                            this,
                            "仍未获得安装权限，请在设置中允许后返回",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    UpdateManager.InstallResult.FAILED -> {
                        pendingApk?.delete()
                        pendingApk = null
                        AlertDialog.Builder(this)
                            .setTitle("无法安装")
                            .setMessage("无法调起系统安装器，请稍后重试")
                            .setPositiveButton("好", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("稍后") { _, _ ->
                apk.delete()
                pendingApk = null
            }
            .show()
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

    /** 调试钩子：验证安装器能被调起（不触发下载） */
    private fun testInstallCached() {
        val apk = java.io.File(java.io.File(cacheDir, "updates"), "goodgym_update.apk")
        if (!apk.exists()) {
            android.util.Log.w("UpdateCheck", "test_install: no cached apk")
            return
        }
        val result = UpdateManager.install(this, apk)
        android.util.Log.i("UpdateCheck", "test_install result=$result")
    }
}
