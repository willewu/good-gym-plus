package com.goodgym.cam

/** 纯 JVM 的更新策略，方便在 testDebugUnitTest 里直接验证。 */
internal object UpdatePolicy {

    fun isHttpsUrl(raw: String): Boolean = try {
        val url = java.net.URL(raw)
        url.protocol.equals("https", ignoreCase = true) && !url.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }

    /** 总长未知（<=0）时不做完整性约束；已知时必须正好收满。 */
    fun isComplete(contentLength: Long, received: Long): Boolean =
        contentLength <= 0L || received == contentLength
}
