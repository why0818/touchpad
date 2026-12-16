package com.qoder.touchpad.phone

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * TCP 客户端：负责与平板端建立连接并发送文本协议指令。
 * 每个实例只用于一次连接。
 */
class TouchClient(private val callback: Callback) {

    interface Callback {
        fun onConnected()
        fun onDisconnected(message: String)
    }

    companion object {
        const val DEFAULT_PORT = 8989
    }

    private val queue = LinkedBlockingQueue<String>(512)
    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    @Volatile var isConnected = false
        private set
    @Volatile private var failureMessage: String? = null
    private var thread: Thread? = null

    fun connect(host: String, port: Int) {
        if (thread != null) return
        failureMessage = null
        running = true
        thread = Thread({ runWorker(host, port) }, "touch-client").also {
            it.priority = Thread.MAX_PRIORITY
            it.start()
        }
    }

    fun send(line: String) {
        if (!isConnected) return
        if (!queue.offer(line)) {
            // 队列满时优先丢弃移动/滚动事件，保证点击类指令不被阻塞
            if (line.startsWith("M ") || line.startsWith("S ")) return
            queue.poll()
            queue.offer(line)
        }
    }

    fun disconnect() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        isConnected = false
        thread?.interrupt()
        thread = null
        queue.clear()
    }

    private fun runWorker(host: String, port: Int) {
        var message = "连接已断开"
        var sock: Socket? = null
        try {
            val s = Socket()
            sock = s
            s.tcpNoDelay = true
            s.keepAlive = true
            AppLog.i("TCP", "连接 $host:$port ...")
            s.connect(InetSocketAddress(host, port), 4000)
            s.soTimeout = 6000
            socket = s
            if (!running) {
                s.close()
                return
            }
            val out = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))

            // 读取线程：同时用于接收服务端心跳回包，及时发现半开/死连接
            Thread({
                try {
                    val input = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    while (running) {
                        input.readLine() ?: break
                    }
                    if (running) failLink("连接已断开", s)
                } catch (e: Exception) {
                    if (running) {
                        val msg = if (e is SocketTimeoutException) "连接超时，正在重连" else "连接已断开"
                        failLink(msg, s)
                    }
                }
            }, "touch-client-reader").start()

            isConnected = true
            AppLog.i("TCP", "TCP 已连接 $host:$port")
            callback.onConnected()
            var lastPing = System.currentTimeMillis()
            while (running) {
                val line = try {
                    queue.poll(900, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                }
                if (line == null) {
                    out.write("P")
                    out.write("\n")
                    out.flush()
                    lastPing = System.currentTimeMillis()
                    continue
                }
                val merged = mergePending(line)
                out.write(merged)
                out.write("\n")
                val now = System.currentTimeMillis()
                if (now - lastPing >= 1000L) {
                    out.write("P")
                    out.write("\n")
                    lastPing = now
                }
                out.flush()
            }
            message = "已断开"
        } catch (e: Exception) {
            AppLog.w("TCP", "发送/连接异常: ${e.javaClass.simpleName}: ${e.message}")
            if (running) {
                message = when (e) {
                    is SocketTimeoutException -> "连接超时，请检查 IP 与网络"
                    is ConnectException -> "连接被拒绝，请确认平板端已开启服务"
                    else -> "连接失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
        } finally {
            AppLog.i("TCP", "TCP 连接结束: ${failureMessage ?: message}")
            running = false
            isConnected = false
            try {
                sock?.close()
            } catch (_: Exception) {
            }
            if (socket === sock) socket = null
            queue.clear()
            callback.onDisconnected(failureMessage ?: message)
        }
    }

    private fun failLink(message: String, s: Socket) {
        if (!running) return
        AppLog.w("TCP", "链路失效: $message")
        failureMessage = message
        running = false
        try {
            s.close()
        } catch (_: Exception) {
        }
        thread?.interrupt()
    }

    /** 网络拥堵时把积压的移动/滚动指令合并成一条，避免延迟越积越大。 */
    private fun mergePending(line: String): String {
        val isMove = line.startsWith("M ")
        val isScroll = line.startsWith("S ")
        if (!isMove && !isScroll) return line
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 3) return line
        var a = parts[1].toFloatOrNull() ?: return line
        var b = parts[2].toFloatOrNull() ?: return line
        val prefix = parts[0]
        while (true) {
            val next = queue.peek() ?: break
            if (!next.startsWith("$prefix ")) break
            val np = next.trim().split(Regex("\\s+"))
            if (np.size < 3) break
            val na = np[1].toFloatOrNull() ?: break
            val nb = np[2].toFloatOrNull() ?: break
            queue.poll()
            a += na
            b += nb
        }
        return String.format(Locale.US, "%s %.2f %.2f", prefix, a, b)
    }
}
