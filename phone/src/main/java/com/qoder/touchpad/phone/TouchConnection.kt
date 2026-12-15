package com.qoder.touchpad.phone

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 进程级连接管理：Activity 重建、切到后台再回来时保持连接，
 * 意外断线后在后台自动重连，无需用户重新点击连接。
 */
object TouchConnection {

    enum class State { DISCONNECTED, CONNECTING, CONNECTED }

    interface Listener {
        fun onStateChanged(state: State, message: String?, host: String, port: Int)
    }

    @Volatile var state: State = State.DISCONNECTED
        private set
    @Volatile var host: String = ""
        private set
    @Volatile var port: Int = TouchClient.DEFAULT_PORT
        private set
    @Volatile var lastError: String? = null
        private set

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var client: TouchClient? = null
    private var shouldStayConnected = false
    private var retryPending = false
    private var generation = 0

    private val retryRunnable = Runnable {
        retryPending = false
        if (shouldStayConnected && client == null) {
            attemptConnect(generation)
        }
    }

    val isActive: Boolean
        get() = state != State.DISCONNECTED || client != null

    fun addListener(listener: Listener) {
        listeners.add(listener)
        dispatchState()
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun connect(host: String, port: Int) {
        AppLog.i("Conn", "开始连接 $host:$port")
        this.host = host
        this.port = port
        shouldStayConnected = true
        lastError = null
        mainHandler.removeCallbacks(retryRunnable)
        retryPending = false
        val old = client
        client = null
        generation++
        try {
            old?.disconnect()
        } catch (_: Exception) {
        }
        attemptConnect(generation)
    }

    /** 已保存地址的静默重连（回到前台时调用，不重置现有连接）。 */
    fun ensureConnected(host: String, port: Int) {
        if (isActive && shouldStayConnected) return
        if (this.host != host || this.port != port) {
            connect(host, port)
        } else if (!isActive && shouldStayConnected) {
            attemptConnect(generation)
        } else if (!shouldStayConnected) {
            connect(host, port)
        }
    }

    fun disconnect() {
        AppLog.i("Conn", "主动断开连接")
        shouldStayConnected = false
        generation++
        mainHandler.removeCallbacks(retryRunnable)
        retryPending = false
        val old = client
        client = null
        try {
            old?.disconnect()
        } catch (_: Exception) {
        }
        lastError = null
        setState(State.DISCONNECTED, null)
    }

    fun send(line: String) {
        val c = client
        if (c != null && c.isConnected) c.send(line)
    }

    private fun attemptConnect(gen: Int) {
        if (!shouldStayConnected || gen != generation) return
        if (client != null) return
        AppLog.i("Conn", "尝试连接 $host:$port")
        setState(State.CONNECTING, lastError)
        val hostNow = host
        val portNow = port
        var c: TouchClient? = null
        c = TouchClient(object : TouchClient.Callback {
            override fun onConnected() {
                mainHandler.post {
                    if (client === c && gen == generation && shouldStayConnected) {
                        AppLog.i("Conn", "连接成功 $host:$port")
                        lastError = null
                        setState(State.CONNECTED, null)
                    }
                }
            }

            override fun onDisconnected(message: String) {
                mainHandler.post {
                    if (client === c) {
                        client = null
                        if (gen != generation || !shouldStayConnected) {
                            if (!shouldStayConnected) setState(State.DISCONNECTED, null)
                            return@post
                        }
                        AppLog.w("Conn", "连接断开: $message，800ms 后自动重连")
                        lastError = message
                        setState(State.CONNECTING, message)
                        scheduleRetry(gen)
                    }
                }
            }
        })
        client = c
        c.connect(hostNow, portNow)
    }

    private fun scheduleRetry(gen: Int) {
        if (retryPending || !shouldStayConnected || gen != generation) return
        retryPending = true
        mainHandler.postDelayed(retryRunnable, 800L)
    }

    private fun setState(newState: State, message: String?) {
        state = newState
        if (message != null) lastError = message
        dispatchState()
    }

    private fun dispatchState() {
        mainHandler.post {
            val s = state
            val msg = lastError
            val h = host
            val p = port
            for (l in listeners) l.onStateChanged(s, msg, h, p)
        }
    }
}
