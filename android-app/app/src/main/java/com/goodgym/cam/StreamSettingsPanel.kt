package com.goodgym.cam

import android.app.Activity
import android.content.SharedPreferences
import android.util.Size
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.camera.core.CameraSelector

/**
 * 推流设置区：摄像头 / 分辨率 / 帧率 / 画质 / 变焦。
 * 只负责控件与本地偏好持久化；相机枚举、推流生命周期仍由 MainActivity 控制。
 */
class StreamSettingsPanel(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val onZoomProgress: (Int) -> Unit,
) : LinearLayout(activity) {

    companion object {
        private val RESOLUTIONS = listOf(
            Size(640, 480), Size(960, 540), Size(1280, 720), Size(1920, 1080)
        )
        private val FPS_OPTIONS = listOf(10, 15, 20, 25, 30)
        private const val QUALITY_MIN = 20
        private const val QUALITY_MAX = 95
    }

    private var entries: List<CameraEntry> = emptyList()
    private var settingsLocked = false

    private val cameraSpinner: Spinner
    private val resolutionSpinner: Spinner
    private val fpsSpinner: Spinner
    private val qualityBar: SeekBar
    private val qualityLabel: TextView
    private val zoomBar: SeekBar
    private val zoomLabel: TextView

    init {
        orientation = VERTICAL
        setPadding(0, 0, 0, 0)

        cameraSpinner = Spinner(activity).apply {
            adapter = ArrayAdapter(
                activity,
                android.R.layout.simple_spinner_item,
                mutableListOf("扫描摄像头…")
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            isEnabled = false
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long
                ) {
                    entries.getOrNull(position)?.let { entry ->
                        prefs.edit().putString("camera_id", entry.id).apply()
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        addView(labelRow("摄像头", cameraSpinner))

        resolutionSpinner = Spinner(activity).apply {
            adapter = ArrayAdapter(
                activity,
                android.R.layout.simple_spinner_item,
                RESOLUTIONS.map { "${it.width}x${it.height}" }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(prefs.getInt("res_index", 0).coerceIn(0, RESOLUTIONS.lastIndex))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long
                ) {
                    prefs.edit().putInt("res_index", position).apply()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        addView(labelRow("分辨率", resolutionSpinner))

        fpsSpinner = Spinner(activity).apply {
            adapter = ArrayAdapter(
                activity,
                android.R.layout.simple_spinner_item,
                FPS_OPTIONS.map { "$it fps" }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(prefs.getInt("fps_index", 2).coerceIn(0, FPS_OPTIONS.lastIndex))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long
                ) {
                    prefs.edit().putInt("fps_index", position).apply()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        addView(labelRow("帧率", fpsSpinner))

        val qualityRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        qualityRow.addView(TextView(activity).apply {
            text = "画质"
            textSize = 15f
        })
        qualityBar = SeekBar(activity).apply {
            max = QUALITY_MAX - QUALITY_MIN
            progress = (prefs.getInt("quality", 60) - QUALITY_MIN)
                .coerceIn(0, QUALITY_MAX - QUALITY_MIN)
        }
        qualityLabel = TextView(activity).apply {
            text = "${QUALITY_MIN + qualityBar.progress}"
            textSize = 15f
            setPadding(dp(8), 0, 0, 0)
        }
        qualityBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val quality = QUALITY_MIN + progress
                qualityLabel.text = "$quality"
                prefs.edit().putInt("quality", quality).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        qualityRow.addView(
            qualityBar,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        qualityRow.addView(qualityLabel)
        addView(qualityRow)

        // 变焦：多摄机型内部切焦段靠 zoom，推流中可实时调
        val zoomRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(4), 0, dp(8))
        }
        zoomRow.addView(TextView(activity).apply {
            text = "变焦"
            textSize = 15f
        })
        zoomBar = SeekBar(activity).apply {
            max = 100
            progress = 0
            isEnabled = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) onZoomProgress(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        zoomLabel = TextView(activity).apply {
            text = "1.0x"
            textSize = 15f
            setPadding(dp(8), 0, 0, 0)
        }
        zoomRow.addView(zoomBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        zoomRow.addView(zoomLabel)
        addView(zoomRow)
    }

    fun setCameras(cameras: List<CameraEntry>) {
        entries = cameras
        (cameraSpinner.adapter as ArrayAdapter<String>).apply {
            clear()
            addAll(cameras.map { it.label })
        }
        cameraSpinner.isEnabled = !settingsLocked && cameras.isNotEmpty()
        if (cameras.isNotEmpty()) {
            val saved = prefs.getString("camera_id", null)
            val index = cameras.indexOfFirst { it.id == saved }.takeIf { it >= 0 } ?: 0
            cameraSpinner.setSelection(index, false)
        }
    }

    fun selectedResolution(): Size {
        val index = resolutionSpinner.selectedItemPosition.coerceIn(0, RESOLUTIONS.lastIndex)
        return RESOLUTIONS[index]
    }

    fun selectedFps(): Int {
        val index = fpsSpinner.selectedItemPosition.coerceIn(0, FPS_OPTIONS.lastIndex)
        return FPS_OPTIONS[index]
    }

    fun selectedQuality(): Int = QUALITY_MIN + qualityBar.progress

    fun selectedSelector(): CameraSelector {
        val index = cameraSpinner.selectedItemPosition
        return entries.getOrNull(index)?.selector ?: CameraSelector.DEFAULT_BACK_CAMERA
    }

    fun setSettingsEnabled(enabled: Boolean) {
        settingsLocked = !enabled
        resolutionSpinner.isEnabled = enabled
        fpsSpinner.isEnabled = enabled
        qualityBar.isEnabled = enabled
        cameraSpinner.isEnabled = enabled && entries.isNotEmpty()
    }

    fun setZoomEnabled(enabled: Boolean) {
        zoomBar.isEnabled = enabled
    }

    fun resetZoom() {
        zoomBar.progress = 0
        zoomLabel.text = "1.0x"
    }

    fun setZoomText(text: String) {
        zoomLabel.text = text
    }

    private fun labelRow(label: String, control: Spinner): LinearLayout =
        LinearLayout(activity).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
            addView(TextView(activity).apply {
                text = label
                textSize = 15f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(control, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
        }

    private fun dp(value: Int) =
        (value * activity.resources.displayMetrics.density).toInt()
}
