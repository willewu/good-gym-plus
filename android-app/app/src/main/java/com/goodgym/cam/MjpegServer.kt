package com.goodgym.cam

import android.net.Uri
import android.util.Log
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 极简 MJPEG over HTTP 服务。
 *  - GET /video?token=...   multipart/x-mixed-replace，与 tools/fake_phone_mjpeg.py 协议一致
 *  - GET /status?token=...  JSON
 * 单客户端：新连接会踢掉旧连接（健身场景一对一）。
 * 访问码错误时直接 401，不进入 stream()，因此不会踢掉正在看的电脑。
 */
class MjpegServer(
    private val port: Int = 8080,
    private val accessCode: String = "",
    private val peerAllowed: (InetAddress) -> Pair<Boolean, String>
) {
    companion object {
        private const val TAG = "MjpegServer"
        private const val BOUNDARY = "frame"
    }

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val latest = AtomicReference<ByteArray?>(null)
    private val frameLock = Object()
    private var frameSeq = 0
    /** 真正写给客户端的帧数：与"编码帧数"不同，能暴露带宽瓶颈 */
    private val sentCount = java.util.concurrent.atomic.AtomicLong()
    /** client/clientCount 必须成对更新；旧连接收尾不能清掉新连接的状态 */
    private val clientLock = Any()
    private var client: Socket? = null

    fun sentFrames(): Long = sentCount.get()

    @Volatile var clientCount = 0
        private set
    @Volatile var statusJson: String = "{}"

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread({
            try {
                val socket = ServerSocket(port)
                serverSocket = socket
                Log.i(TAG, "listening on $port")
                while (running.get()) {
                    val peer = try {
                        socket.accept()
                    } catch (error: Exception) {
                        if (running.get()) Log.w(TAG, "accept: ${error.message}")
                        break
                    }
                    val (allowed, reason) = peerAllowed(peer.inetAddress)
                    if (!allowed) {
                        Log.w(TAG, "rejected ${peer.inetAddress.hostAddress}: $reason")
                        try { peer.close() } catch (_: Exception) {}
                        continue
                    }
                    Thread({ serve(peer) }, "mjpeg-client").apply { isDaemon = true; start() }
                }
            } catch (error: Exception) {
                Log.e(TAG, "server loop: ${error.message}")
            }
        }, "mjpeg-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        val active = synchronized(clientLock) {
            val current = client
            client = null
            clientCount = 0
            current
        }
        try { active?.close() } catch (_: Exception) {}
        serverSocket = null
        acceptThread = null
    }

    /** 相机线程调用；只保留最新一帧，旧帧自然被覆盖（背压） */
    fun submitFrame(jpeg: ByteArray) {
        synchronized(frameLock) {
            latest.set(jpeg)
            frameSeq++
            frameLock.notifyAll()
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000  // 慢连接不能长期占着握手线程
            val reader = socket.getInputStream().bufferedReader()
            val requestLine = reader.readLine() ?: return
            var headerToken: String? = null
            var line = reader.readLine()
            while (!line.isNullOrEmpty()) {
                val separator = line.indexOf(':')
                if (separator > 0 && line.substring(0, separator).trim()
                        .equals("X-Auth-Token", ignoreCase = true)
                ) {
                    headerToken = line.substring(separator + 1).trim()
                }
                line = reader.readLine()
            }
            val target = requestLine.split(' ').getOrNull(1) ?: "/"
            val uri = Uri.parse(target)
            val path = uri.path ?: "/"
            val token = uri.getQueryParameter("token") ?: headerToken
            val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

            when {
                path.startsWith("/status") -> {
                    if (!isAuthorized(token)) {
                        sendUnauthorized(out)
                        return
                    }
                    val body = statusJson.toByteArray()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.write(body)
                    out.flush()
                }
                path.startsWith("/video") -> {
                    if (!isAuthorized(token)) {
                        sendUnauthorized(out)
                        return
                    }
                    stream(out, socket)
                }
                else -> {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "serve: ${error.message}")
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /** 空访问码表示不启用鉴权（仅用于本地测试）。 */
    private fun isAuthorized(candidate: String?): Boolean {
        if (accessCode.isBlank()) return true
        if (candidate.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            candidate.toByteArray(Charsets.UTF_8),
            accessCode.toByteArray(Charsets.UTF_8),
        )
    }

    private fun sendUnauthorized(out: OutputStream) {
        val body = "需要访问码：请在电脑端输入手机屏幕上显示的数字\n".toByteArray(Charsets.UTF_8)
        out.write(
            ("HTTP/1.1 401 Unauthorized\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun stream(out: OutputStream, socket: Socket) {
        // 原子地换上新客户端，旧连接在锁外关闭
        val previous = synchronized(clientLock) {
            val old = client
            client = socket
            clientCount = 1
            old
        }
        try { previous?.close() } catch (_: Exception) {}

        try {
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                    "Cache-Control: no-store\r\nPragma: no-cache\r\nConnection: close\r\n\r\n").toByteArray()
            )
            out.flush()

            var lastSeq = -1
            while (running.get() && !socket.isClosed) {
                val (seq, jpeg) = awaitFrame(lastSeq)
                if (jpeg == null || seq == lastSeq) continue
                lastSeq = seq
                out.write("--$BOUNDARY\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n".toByteArray())
                out.write(jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
                sentCount.incrementAndGet()
            }
        } finally {
            // 只有当前客户端才有资格清状态；旧连接收尾不能误清新连接
            synchronized(clientLock) {
                if (client === socket) {
                    client = null
                    clientCount = 0
                }
            }
        }
    }

    private fun awaitFrame(lastSeq: Int): Pair<Int, ByteArray?> {
        synchronized(frameLock) {
            if (frameSeq == lastSeq) {
                try { frameLock.wait(1000) } catch (_: InterruptedException) {}
            }
            return frameSeq to latest.get()
        }
    }
}
