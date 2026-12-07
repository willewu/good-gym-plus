package com.goodgym.cam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import java.util.Locale
import kotlin.math.sqrt

data class CameraEntry(
    val id: String,
    val facing: Int,
    val equiv: Double,
    val label: String,
    val selector: CameraSelector,
)

/** 逻辑摄像头枚举与 35mm 等效焦距分类。 */
object CameraCatalog {

    fun enumerate(context: Context, provider: ProcessCameraProvider): List<CameraEntry> {
        val entries = mutableListOf<CameraEntry>()
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (info in provider.availableCameraInfos) {
            try {
                val camera2 = Camera2CameraInfo.from(info)
                val id = camera2.cameraId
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
                        sensor.width.toDouble() * sensor.width +
                            sensor.height.toDouble() * sensor.height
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
                entries.add(
                    CameraEntry(
                        id = id,
                        facing = facing,
                        equiv = equiv,
                        label = "$facingText·$kind $equivText$subText",
                        selector = selector,
                    )
                )
            } catch (error: Exception) {
                Log.w("CameraCatalog", "skip camera: ${error.message}")
            }
        }
        return entries.sortedWith(
            compareBy({ it.facing != CameraCharacteristics.LENS_FACING_BACK }, { it.equiv })
        )
    }
}
