package com.goodgym.cam

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/**
 * 应用内更新的 UI 与流程：检查、下载、取消、安装权限续装。
 * 从 MainActivity 拆出，Activity 只负责把状态文字转给 status bar。
 */
class UpdateCenter(
    private val activity: Activity,
    private val statusSink: (String) -> Unit,
    private val isStreaming: () -> Boolean,
) {

    companion object {
        /** 更新清单（GitHub Contents API；raw 域名在国内常被干扰） */
        private const val MANIFEST_URL =
            "https://api.github.com/repos/willewu/goodgym-cam-releases/contents/update_manifest.json"
    }

    private lateinit var updateButton: Button
    private lateinit var versionView: TextView
    private var activeDownload: UpdateManager.DownloadTask? = null
    private var downloadCancelledByUser = false
    private var pendingApk: java.io.File? = null
    private var waitingForInstallPermission = false

    val row: LinearLayout

    init {
        versionView = TextView(activity).apply {
            text = "v${versionName()}（${versionCode()}）"
            textSize = 13f
        }
        updateButton = Button(activity).apply {
            text = "检查更新"
            setOnClickListener { checkUpdates() }
        }
        row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
            addView(versionView, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(updateButton)
        }
    }

    fun checkUpdates() {
        updateButton.isEnabled = false
        updateButton.text = "检查中…"
        UpdateManager.check(MANIFEST_URL, versionCode()) { result ->
            updateButton.isEnabled = true
            updateButton.text = "检查更新"
            Log.i("UpdateCheck", when (result) {
                is UpdateManager.CheckResult.Available ->
                    "available code=${result.manifest.versionCode} name=${result.manifest.versionName}"
                UpdateManager.CheckResult.UpToDate -> "up-to-date current=${versionCode()}"
                is UpdateManager.CheckResult.Error -> "error ${result.message}"
            })
            when (result) {
                is UpdateManager.CheckResult.Available -> showUpdateDialog(result.manifest)
                UpdateManager.CheckResult.UpToDate -> AlertDialog.Builder(activity)
                    .setTitle("检查更新")
                    .setMessage("当前已是最新版本 v${versionName()}（${versionCode()}）")
                    .setPositiveButton("好", null)
                    .show()
                is UpdateManager.CheckResult.Error -> AlertDialog.Builder(activity)
                    .setTitle("检查更新")
                    .setMessage(result.message)
                    .setPositiveButton("好", null)
                    .show()
            }
        }
    }

    fun onResume() {
        // 从"安装未知应用"设置页返回：更新包已下载好，直接提示继续安装，不再重新下载
        if (waitingForInstallPermission && pendingApk?.exists() == true) {
            waitingForInstallPermission = false
            promptInstallPending()
        }
    }

    fun onDestroy() {
        activeDownload?.cancel()
        activeDownload = null
    }

    /** 调试钩子：验证安装器能被调起（不触发下载） */
    fun testInstallCached() {
        val apk = java.io.File(java.io.File(activity.cacheDir, "updates"), "goodgym_update.apk")
        if (!apk.exists()) {
            Log.w("UpdateCheck", "test_install: no cached apk")
            return
        }
        val result = UpdateManager.install(activity, apk)
        Log.i("UpdateCheck", "test_install result=$result")
    }

    private fun showUpdateDialog(manifest: UpdateManager.Manifest) {
        val suffix = if (isStreaming()) "\n\n（更新会中断当前推流）" else ""
        AlertDialog.Builder(activity)
            .setTitle("发现新版本 v${manifest.versionName}（${manifest.versionCode}）")
            .setMessage(manifest.changelog.ifBlank { "建议更新到最新版本。" } + suffix)
            .setPositiveButton("下载并安装") { _, _ -> downloadUpdate(manifest) }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun downloadUpdate(manifest: UpdateManager.Manifest) {
        downloadCancelledByUser = false
        var task: UpdateManager.DownloadTask? = null
        val progress = ProgressDialog(activity).apply {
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
            context = activity,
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
                if (!activity.isFinishing && !activity.isDestroyed) {
                    progress.dismiss()
                    if (downloadCancelledByUser) {
                        statusSink("已取消更新")
                    } else if (file == null) {
                        AlertDialog.Builder(activity)
                            .setTitle("下载失败")
                            .setMessage(error ?: "请稍后重试")
                            .setPositiveButton("好", null)
                            .show()
                    } else {
                        pendingApk = file
                        when (UpdateManager.install(activity, file)) {
                            UpdateManager.InstallResult.STARTED -> pendingApk = null
                            UpdateManager.InstallResult.NEEDS_PERMISSION -> {
                                waitingForInstallPermission = true
                                Toast.makeText(
                                    activity,
                                    "已打开设置，请允许安装未知应用；返回后会提示继续安装",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                            UpdateManager.InstallResult.FAILED -> {
                                pendingApk = null
                                AlertDialog.Builder(activity)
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
            AlertDialog.Builder(activity)
                .setTitle("更新包不可用")
                .setMessage("更新包已被清理，请重新检查更新")
                .setPositiveButton("好", null)
                .show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("继续安装")
            .setMessage("更新包已下载完成，是否现在安装？")
            .setPositiveButton("继续安装") { _, _ ->
                when (UpdateManager.install(activity, apk)) {
                    UpdateManager.InstallResult.STARTED -> pendingApk = null
                    UpdateManager.InstallResult.NEEDS_PERMISSION -> {
                        waitingForInstallPermission = true
                        Toast.makeText(
                            activity,
                            "仍未获得安装权限，请在设置中允许后返回",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    UpdateManager.InstallResult.FAILED -> {
                        pendingApk?.delete()
                        pendingApk = null
                        AlertDialog.Builder(activity)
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

    private fun versionCode(): Int = try {
        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION") info.versionCode
        }
    } catch (error: Exception) {
        0
    }

    private fun versionName(): String = try {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "?"
    } catch (error: Exception) {
        "?"
    }

    private fun dp(value: Int) =
        (value * activity.resources.displayMetrics.density).toInt()
}
