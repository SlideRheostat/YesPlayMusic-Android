package com.litemusic

import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * 本地回环 HTTP 代理：让 MediaPlayer 从“仍在写入”的缓存文件边下边播。
 *
 * 背景：MediaPlayer 直接读一个不断增长的本地文件时，时长和 EOF 都按打开时的文件大小
 * 计算，20 秒的临时文件会被当成整首歌。这里在本机 127.0.0.1 启动一个最小 HTTP 服务，
 * 按音频的完整 Content-Length 返回时长信息，并在请求位置尚未下载完成时等待下载线程
 * 继续写入；Range 请求因此也能支持拖动进度。
 *
 * 只监听回环地址，且每个下载会话使用随机 token，外部无法访问。
 */
object AudioStreamProxy {

    private const val TAG = "LiteMusic-Proxy"

    /** 单次等待下载推进的最长时间，避免连接线程永久挂起 */
    private const val WAIT_SLICE_MS = 1_000L

    /** 连续这么久没有新字节写入则结束响应，让 MediaPlayer 走错误/完成回调 */
    private const val STALL_TIMEOUT_MS = 20_000L

    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port = 0

    private val sessions = ConcurrentHashMap<String, Session>()

    class Session internal constructor(
        internal val key: String,
        @Volatile internal var path: File,
        @Volatile internal var total: Long,
    ) {
        @Volatile
        internal var downloaded = 0L

        @Volatile
        internal var complete = false

        @Volatile
        internal var failed = false

        @Volatile
        internal var cancelled = false

        @Volatile
        internal var mime = "application/octet-stream"

        private val lock = Object()

        internal fun advance(bytes: Long) {
            if (bytes <= 0) return
            downloaded += bytes
            synchronized(lock) { lock.notifyAll() }
        }

        internal fun markComplete(finalPath: File) {
            path = finalPath
            complete = true
            synchronized(lock) { lock.notifyAll() }
        }

        internal fun markFailed() {
            failed = true
            synchronized(lock) { lock.notifyAll() }
        }

        internal fun markCancelled() {
            cancelled = true
            synchronized(lock) { lock.notifyAll() }
        }

        /** 等到下载位置超过 [lastSeen] 或会话结束；返回是否有新进展 */
        internal fun awaitMore(lastSeen: Long, timeoutMs: Long): Boolean {
            synchronized(lock) {
                if (downloaded > lastSeen || complete || failed || cancelled) return true
                try {
                    lock.wait(timeoutMs)
                } catch (_: InterruptedException) {
                    return true
                }
                return downloaded > lastSeen || complete || failed || cancelled
            }
        }
    }

    /** 新建下载会话；同一时刻只保留当前会话，旧播放器在切歌时已释放 */
    fun start(path: File, total: Long): Session {
        ensureServer()
        val key = Integer.toHexString(System.identityHashCode(path)) + "-" + System.nanoTime()
        sessions.clear()
        val session = Session(key, path, total)
        sessions[key] = session
        return session
    }

    fun url(session: Session): String = "http://127.0.0.1:$port/${session.key}"

    fun release(session: Session) {
        sessions.remove(session.key)
    }

    private fun ensureServer() {
        if (serverSocket != null) return
        synchronized(this) {
            if (serverSocket != null) return
            val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            Thread({
                while (true) {
                    val socket = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    Thread({ handle(socket) }, "AudioStreamConn").apply { isDaemon = true }.start()
                }
            }, "AudioStreamProxy").apply { isDaemon = true }.start()
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = socket.getInputStream()
            val output = BufferedOutputStream(socket.getOutputStream())
            val reader = input.bufferedReader(Charsets.ISO_8859_1)
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val key = parts[1].trimStart('/')
            var rangeStart = 0L
            var rangeEnd = -1L
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    val value = line.substringAfter('=').trim()
                    val first = value.substringBefore('-').trim()
                    val second = value.substringAfter('-', "").trim()
                    rangeStart = first.toLongOrNull() ?: 0L
                    rangeEnd = second.toLongOrNull() ?: -1L
                }
            }

            val session = sessions[key]
            if (session == null) {
                writeError(output, 404)
                return
            }
            val total = session.total
            if (total <= 0) {
                writeError(output, 503)
                return
            }
            val hasRange = rangeStart > 0L || rangeEnd >= 0L
            if (rangeStart >= total) {
                writeError(output, 416)
                return
            }
            val end = if (rangeEnd in rangeStart until total) rangeEnd else total - 1
            val length = end - rangeStart + 1

            val header = buildString {
                append(if (hasRange) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                append("Content-Type: ").append(session.mime).append("\r\n")
                append("Content-Length: ").append(length).append("\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (hasRange) {
                    append("Content-Range: bytes ")
                        .append(rangeStart).append('-').append(end).append('/').append(total)
                        .append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            output.flush()
            if (method == "HEAD") return
            stream(session, rangeStart, end, output)
        } catch (_: Throwable) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /**
     * 从 [start] 到 [end] 顺序写出；若目标位置尚未下载，等待下载线程推进。
     * 重命名到正式缓存文件后，已打开的 RandomAccessFile 仍指向同一 inode，
     * 当前连接可继续读完；新的 Range 请求会打开最终路径。
     */
    private fun stream(
        session: Session,
        start: Long,
        end: Long,
        output: BufferedOutputStream,
    ) {
        RandomAccessFile(session.path, "r").use { raf ->
            raf.seek(start)
            var pos = start
            val buffer = ByteArray(64 * 1024)
            var idleSince = System.currentTimeMillis()
            while (pos <= end) {
                val available = session.downloaded
                if (pos >= available) {
                    if (session.cancelled || session.failed) break
                    if (session.complete && available >= session.total) break
                    val progressed = session.awaitMore(available, WAIT_SLICE_MS)
                    if (progressed) {
                        idleSince = System.currentTimeMillis()
                    } else if (System.currentTimeMillis() - idleSince > STALL_TIMEOUT_MS) {
                        Log.w(TAG, "stall at $pos/$end")
                        break
                    }
                    continue
                }
                val canRead = minOf(available - pos, end - pos + 1, buffer.size.toLong()).toInt()
                if (canRead <= 0) continue
                val read = try {
                    raf.read(buffer, 0, canRead)
                } catch (_: Throwable) {
                    break
                }
                if (read <= 0) {
                    Thread.sleep(20)
                    continue
                }
                output.write(buffer, 0, read)
                output.flush()
                pos += read
            }
        }
    }

    private fun writeError(output: BufferedOutputStream, code: Int) {
        val body = "proxy error".toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code Error\r\nContent-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        try {
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            output.write(body)
            output.flush()
        } catch (_: Throwable) {
        }
    }
}
