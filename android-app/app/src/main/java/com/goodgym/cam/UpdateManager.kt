package com.goodgym.cam

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

/**
 * 应用内更新（照搬看房记录 / 拾光日记的清单约定）：
 *  1. 拉取远程 JSON 清单，versionCode 高于本机即提示
 *  2. 下载 APK 到缓存目录（主源 + 镜像，慢源 8 秒/128KB 未达标即切换）
 *  3. FileProvider + ACTION_VIEW 调起系统安装器覆盖安装
 *
 * 清单示例：
 *  {"versionCode": 2, "versionName": "1.1", "apkUrl": "https://.../app-debug.apk",
 *   "changelog": "...", "mirrors": ["..."], "sha256": "..."}
 *
 * 只依赖框架类：HTTP 用 HttpURLConnection，线程用 Thread，不引入 OkHttp/协程。
 */
object UpdateManager {

    data class Manifest(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val changelog: String,
        val mirrors: List<String>,
        val sha256: String,
    )

    sealed class CheckResult {
        data class Available(val manifest: Manifest) : CheckResult()
        data object UpToDate : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    private val main = Handler(Looper.getMainLooper())

    fun check(manifestUrl: String, currentCode: Int, onResult: (CheckResult) -> Unit) {
        Thread {
            val result = try {
                if (manifestUrl.isBlank()) {
                    CheckResult.Error("尚未设置更新地址")
                } else {
                    val conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10_000
                        readTimeout = 20_000
                        // GitHub Contents API 需要该头才返回原始内容；其他托管方无副作用
                        setRequestProperty("Accept", "application/vnd.github.raw+json")
                        setRequestProperty("User-Agent", "GoodGYMCam")
                    }
                    try {
                        if (conn.responseCode !in 200..299) {
                            CheckResult.Error(friendlyHttp(conn.responseCode))
                        } else {
                            val body = conn.inputStream.bufferedReader().use { it.readText() }
                            val manifest = parseManifest(body)
                            when {
                                manifest == null -> CheckResult.Error("版本信息读取失败，请稍后重试")
                                manifest.versionCode > currentCode -> CheckResult.Available(manifest)
                                else -> CheckResult.UpToDate
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
            } catch (error: Exception) {
                CheckResult.Error(friendlyError(error))
            }
            main.post { onResult(result) }
        }.apply { isDaemon = true }.start()
    }

    private fun friendlyHttp(code: Int): String = when (code) {
        404 -> "未找到版本信息（清单仓库或文件尚未创建）"
        403, 429 -> "访问过于频繁或网络受限，请稍后再试"
        in 500..599 -> "更新服务器暂时不可用，请稍后重试"
        else -> "网络异常（$code），请稍后重试"
    }

    private fun friendlyError(error: Exception): String = when (error) {
        is java.net.UnknownHostException -> "无法连接更新服务器，请检查网络"
        is java.net.SocketTimeoutException -> "连接更新服务器超时，请检查网络"
        is IOException -> "网络异常，请检查网络后重试"
        else -> "检查更新失败：${error.message}"
    }

    /**
     * 解析清单：优先直接解析；失败时解包 GitHub Contents API 的 wrapper
     * （未带 Accept 头时返回 {"content": "<base64>", "encoding": "base64"}）。
     */
    fun parseManifest(body: String): Manifest? = runCatching {
        val root = JSONObject(body)
        fromJson(root) ?: run {
            val encoded = root.optString("content", "").takeIf { it.isNotBlank() }
                ?: return@runCatching null
            val decoded = String(Base64.getMimeDecoder().decode(encoded), Charsets.UTF_8)
            fromJson(JSONObject(decoded))
        }
    }.getOrNull()

    private fun fromJson(obj: JSONObject): Manifest? {
        if (!obj.has("versionCode")) return null
        val apk = obj.optString("apkUrl", "")
        if (apk.isBlank()) return null
        val mirrors = obj.optJSONArray("mirrors")?.let { array: JSONArray ->
            (0 until array.length()).mapNotNull {
                array.optString(it).takeIf { url -> url.isNotBlank() }
            }
        } ?: emptyList()
        return Manifest(
            versionCode = obj.optInt("versionCode", 0),
            versionName = obj.optString("versionName", ""),
            apkUrl = apk,
            changelog = obj.optString("changelog", ""),
            mirrors = mirrors,
            sha256 = obj.optString("sha256", "").lowercase(),
        )
    }

    private const val SLOW_CHECK_MS = 8_000L
    private const val SLOW_MIN_BYTES = 128 * 1024L

    /** 按顺序尝试主源与镜像，成功返回文件；进度回调 (百分比, 字节/秒)，总长未知时百分比为 -1 */
    fun download(
        context: Context,
        urls: List<String>,
        expectedSha256: String,
        onProgress: (percent: Int, speedBps: Long) -> Unit,
        onDone: (File?, String?) -> Unit,
    ) {
        Thread {
            var lastError: String? = null
            for (url in urls) {
                try {
                    val file = downloadFrom(context, url, onProgress)
                    if (expectedSha256.isNotBlank() && sha256Of(file) != expectedSha256) {
                        file.delete()
                        lastError = "安装包校验未通过，请重新下载"
                        continue
                    }
                    main.post { onDone(file, null) }
                    return@Thread
                } catch (error: Exception) {
                    lastError = error.message
                }
            }
            main.post { onDone(null, lastError ?: "下载失败，请检查网络后重试") }
        }.apply { isDaemon = true }.start()
    }

    private fun downloadFrom(
        context: Context,
        url: String,
        onProgress: (percent: Int, speedBps: Long) -> Unit,
    ): File {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "GoodGYMCam")
        }
        try {
            if (conn.responseCode !in 200..299) throw IOException("下载失败：HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong
            val target = File(File(context.cacheDir, "updates"), "goodgym_update.apk")
            target.parentFile?.mkdirs()
            val startedAt = System.currentTimeMillis()
            var received = 0L
            var windowStart = startedAt
            var windowBytes = 0L
            var speed = 0L
            conn.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        received += read
                        windowBytes += read
                        val now = System.currentTimeMillis()
                        if (now - windowStart >= 500) {
                            speed = windowBytes * 1000 / (now - windowStart)
                            windowStart = now
                            windowBytes = 0
                        }
                        // 起步过慢就放弃当前源，交给下一个
                        if (now - startedAt >= SLOW_CHECK_MS && received < SLOW_MIN_BYTES) {
                            throw IOException("下载过慢：$url")
                        }
                        val percent = if (total > 0) ((received * 100) / total).toInt() else -1
                        main.post { onProgress(percent, speed) }
                    }
                    output.flush()
                }
            }
            return target
        } finally {
            conn.disconnect()
        }
    }

    fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 调起系统安装器；返回 false 表示需要"安装未知应用"权限（已跳去设置页）
     * 或调起安装器失败。缺少 REQUEST_INSTALL_PACKAGES 声明时，
     * canRequestPackageInstalls() 会抛 SecurityException——这里兜住，避免更新时崩溃。
     */
    fun install(context: Context, apk: File): Boolean {
        val needsPermission = try {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
        } catch (error: Exception) {
            Log.w("UpdateManager", "canRequestPackageInstalls failed: ${error.message}")
            false  // 查询失败时按"可安装"处理，让系统安装器自己裁决
        }
        if (needsPermission) {
            return try {
                context.startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                false
            } catch (error: Exception) {
                Log.e("UpdateManager", "open install settings failed: ${error.message}")
                false
            }
        }
        return try {
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (error: Exception) {
            Log.e("UpdateManager", "start installer failed: ${error.message}")
            false
        }
    }
}
