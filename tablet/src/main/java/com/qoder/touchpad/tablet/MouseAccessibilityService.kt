package com.qoder.touchpad.tablet

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Path
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 平板端核心服务：
 *  - 监听 TCP 端口，接收手机触摸板指令
 *  - 维护虚拟光标坐标并绘制悬浮光标
 *  - 通过 dispatchGesture 注入点击、滚动、拖拽手势
 */
class MouseAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "TouchpadService"
        const val PORT = 8989

        private const val NOTIFICATION_CHANNEL = "touchpad_service"
        private const val NOTIFICATION_ID = 1

        private const val MOVE_GAIN = 1.0f
        private const val SCROLL_GAIN = 1.5f
        private const val DRAG_SEGMENT_DURATION = 18L
        private const val DRAG_RETRY_DELAY = 16L
        private const val EDGE_ZONE_DP = 28f
        private const val EDGE_NAV_DISTANCE_DP = 48f
        private const val CURSOR_HIDE_DELAY_MS = 4000L

        @Volatile
        var serviceRunning = false
            private set

        @Volatile
        var clientConnected = false
            private set

        @Volatile
        var clientAddress: String? = null
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var overlay: CursorOverlay

    private var density = 1f
    private var screenW = 0
    private var screenH = 0

    // 光标状态（仅主线程访问）
    private var cursorX = 0f
    private var cursorY = 0f

    // 手势状态（仅主线程访问）
    private var clickInFlight = false
    private var clickRight = false
    private var scrollInFlight = false
    private var scrollAccumDp = 0f
    private var scrollAccumXDp = 0f
    private val scrollTouchSlopPx: Float by lazy {
        ViewConfiguration.get(this).scaledTouchSlop.toFloat()
    }
    private var lastZoomAt = 0L
    private var dragHoldUntil = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var dragActive = false      // 手机端已按下（DN 已收到，UP 未收到）
    private var dragStarted = false     // 初始按压手势已注入
    private var dragStroke: StrokeDescription? = null
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragAnchorX = 0f   // 拖拽真正的起点（按下时的位置，不随移动改变）
    private var dragAnchorY = 0f
    private var dragInFlight = false    // 当前拖拽分段手势仍在执行（保证一次只派发一段）
    private var dragEnding = false      // 已收到 UP，等待当前分段结束后再结束手势
    private var dragSeq = 0
    private var edgePending = false     // 在屏幕边缘按下，等待判断是否为系统导航手势
    private var edgeLeft = false
    private var edgeRight = false
    private var edgeBottom = false
    private var edgeStartX = 0f
    private var edgeStartY = 0f
    private var edgeNavArmed = false
    private var edgeNavAction = 0
    private var edgeNavLabel = ""
    private var edgeNativeActive = false   // 边缘手势以真实触摸轨迹注入，交给系统原生处理
    private var edgeAnchorX = 0f
    private var edgeAnchorY = 0f
    private var scrollIndicatorActive = false
    private var scrollIndicatorHorizontal = false

    private val clearScrollIndicator = Runnable {
        scrollIndicatorActive = false
        refreshOverlayMode()
    }

    private val hideCursorRunnable = Runnable {
        if (dragActive || clickInFlight || scrollInFlight || scrollIndicatorActive) {
            scheduleCursorHide()
            return@Runnable
        }
        if (::overlay.isInitialized && overlay.isVisible) overlay.hide()
    }

    private fun scheduleCursorHide() {
        handler.removeCallbacks(hideCursorRunnable)
        handler.postDelayed(hideCursorRunnable, CURSOR_HIDE_DELAY_MS)
    }

    /** 有操作时唤醒光标并重新计时自动隐藏 */
    private fun wakeCursor() {
        if (!::overlay.isInitialized || !clientConnected) return
        if (!overlay.isVisible || !overlay.isAttached) {
            overlay.show(cursorX, cursorY)
            refreshOverlayMode()
        }
        scheduleCursorHide()
    }

    private fun refreshOverlayMode() {
        if (!::overlay.isInitialized || !overlay.isVisible) return
        val mode = when {
            dragActive -> CursorOverlay.Mode.PRESSED
            clickInFlight -> if (clickRight) CursorOverlay.Mode.PRESSED_RIGHT else CursorOverlay.Mode.PRESSED
            scrollIndicatorActive -> if (scrollIndicatorHorizontal) {
                CursorOverlay.Mode.SCROLL_H
            } else {
                CursorOverlay.Mode.SCROLL_V
            }
            else -> CursorOverlay.Mode.NORMAL
        }
        overlay.setMode(mode)
    }

    // 网络服务
    @Volatile
    private var serverStopped = false
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    @Volatile
    private var discoveryStopped = false
    private var discoverySocket: DatagramSocket? = null
    private var discoveryThread: Thread? = null
    @Volatile
    private var activeClient: Socket? = null

    // ---------------- 生命周期 ----------------

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppLog.init(this)
        Log.i(TAG, "onServiceConnected")
        AppLog.i("Service", "无障碍服务已连接")
        serviceRunning = true

        val metrics = resources.displayMetrics
        density = metrics.density
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels

        cursorX = screenW / 2f
        cursorY = screenH / 2f
        overlay = CursorOverlay(this)

        acquireKeepAliveLocks()
        startForegroundSafe()
        startServer()
    }

    /** 保持 CPU 与 Wi-Fi 唤醒，避免平板进入后台后服务被冻结导致断联 */
    private fun acquireKeepAliveLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "TouchpadTablet:service"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            AppLog.w("Service", "获取 WakeLock 失败: ${e.message}")
        }
        try {
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                wifiLock = wm.createWifiLock(mode, "TouchpadTablet:wifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            AppLog.w("Service", "获取 WifiLock 失败: ${e.message}")
        }
    }

    private fun releaseKeepAliveLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val metrics = resources.displayMetrics
        density = metrics.density
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels
        clampCursor()
        if (overlay.isVisible) overlay.moveTo(cursorX, cursorY)
        scheduleCursorHide()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        AppLog.i("Service", "无障碍服务已销毁")
        serviceRunning = false
        stopServer()
        releaseKeepAliveLocks()
        handler.removeCallbacksAndMessages(null)
        endDragImmediately()
        if (::overlay.isInitialized) overlay.hide()
        try {
            stopForeground(true)
        } catch (_: Exception) {
        }
        clientConnected = false
        clientAddress = null
        super.onDestroy()
    }

    // ---------------- 前台通知 ----------------

    private fun startForegroundSafe() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL,
                    "触摸板服务",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            startForeground(NOTIFICATION_ID, buildNotification("正在等待手机连接…"))
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
        }
    }

    private fun updateNotification() {
        val text = if (clientConnected) "已连接手机 ${clientAddress ?: ""}" else "正在等待手机连接…"
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("触摸板鼠标已启用")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    // ---------------- TCP 服务 ----------------

    private fun startServer() {
        if (serverThread != null) return
        serverStopped = false
        serverThread = Thread({
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PORT))
                serverSocket = ss
                AppLog.i("Server", "监听端口 $PORT")
                while (!serverStopped) {
                    val client = try {
                        ss.accept()
                    } catch (e: Exception) {
                        break
                    }
                    val old = activeClient
                    activeClient = client
                    if (old != null) AppLog.i("Server", "新连接到达，关闭旧连接")
                    try {
                        old?.close()
                    } catch (_: Exception) {
                    }
                    Thread({ handleClient(client) }, "touchpad-client").start()
                }
            } catch (e: Exception) {
                Log.e(TAG, "server error", e)
                AppLog.e("Server", "服务监听异常: ${e.message}", e)
            }
        }, "touchpad-server").also { it.start() }
        startDiscoveryResponder()
    }

    /** UDP 广播发现：手机端在同一热点/局域网下搜索平板时返回本机信息 */
    private fun startDiscoveryResponder() {
        if (discoveryThread != null) return
        discoveryStopped = false
        discoveryThread = Thread({
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                discoverySocket = sock
                val buf = ByteArray(128)
                while (!discoveryStopped) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(packet)
                    } catch (_: Exception) {
                        break
                    }
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (msg == "TP_DISCOVER") {
                        val reply = "TP_TABLET $PORT".toByteArray(Charsets.UTF_8)
                        try {
                            sock.send(
                                DatagramPacket(reply, reply.size, packet.address, packet.port)
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (e: Exception) {
                AppLog.w("Server", "发现服务异常: ${e.message}")
            } finally {
                try {
                    sock?.close()
                } catch (_: Exception) {
                }
                if (discoverySocket === sock) discoverySocket = null
            }
        }, "touchpad-discovery").also { it.start() }
    }

    private fun stopServer() {
        serverStopped = true
        discoveryStopped = true
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        try {
            activeClient?.close()
        } catch (_: Exception) {
        }
        activeClient = null
        serverSocket = null
        serverThread?.interrupt()
        serverThread = null
        try {
            discoverySocket?.close()
        } catch (_: Exception) {
        }
        discoverySocket = null
        discoveryThread?.interrupt()
        discoveryThread = null
    }

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
        } catch (_: Exception) {
        }
        try {
            // 手机端每约 1 秒发送一次心跳；放宽超时，避免系统短暂冻结时误判断联
            client.soTimeout = 20000
        } catch (_: Exception) {
        }
        try {
            client.keepAlive = true
        } catch (_: Exception) {
        }
        clientConnected = true
        clientAddress = try {
            client.inetAddress?.hostAddress
        } catch (_: Exception) {
            null
        }
        AppLog.i("Server", "手机已连接: ${clientAddress ?: "unknown"}")
        handler.post {
            if (activeClient === client) {
                clampCursor()
                overlay.show(cursorX, cursorY)
                refreshOverlayMode()
                scheduleCursorHide()
                updateNotification()
            }
        }

        try {
            BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8)).use { reader ->
                val out = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))
                while (!serverStopped && activeClient === client) {
                    val line = try {
                        reader.readLine()
                    } catch (e: SocketTimeoutException) {
                        AppLog.w("Server", "手机端心跳超时，关闭失效连接")
                        break
                    } ?: break
                    if (line == "P") {
                        try {
                            out.write("K")
                            out.write("\n")
                            out.flush()
                        } catch (_: Exception) {
                        }
                        continue
                    }
                    if (line.isNotEmpty()) {
                        handler.post { processLine(line) }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.w("Server", "连接异常: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
            if (activeClient === client) {
                AppLog.i("Server", "手机连接断开")
                activeClient = null
                clientConnected = false
                clientAddress = null
                handler.post {
                    finishDrag()
                    scrollIndicatorActive = false
                    handler.removeCallbacks(clearScrollIndicator)
                    handler.removeCallbacks(hideCursorRunnable)
                    if (::overlay.isInitialized) overlay.hide()
                    updateNotification()
                }
            }
        }
    }

    // ---------------- 指令处理（主线程） ----------------

    private fun processLine(line: String) {
        val parts = line.trim().split(Regex("\\s+"))
        wakeCursor()
        when (parts[0]) {
            "M" -> {
                if (parts.size >= 3) {
                    val dx = parts[1].toFloatOrNull() ?: return
                    val dy = parts[2].toFloatOrNull() ?: return
                    moveCursor(dx, dy)
                }
            }
            "C" -> click(right = false)
            "R" -> click(right = true)
            "S" -> {
                val dy = parts.getOrNull(1)?.toFloatOrNull() ?: return
                val dx = parts.getOrNull(2)?.toFloatOrNull() ?: 0f
                scroll(dx, dy)
            }
            "DN" -> beginDrag()
            "UP" -> finishDrag()
            "T" -> {
                val payload = parts.getOrNull(1) ?: ""
                val text = if (payload.isEmpty()) {
                    ""
                } else {
                    try {
                        String(Base64.decode(payload, Base64.DEFAULT), Charsets.UTF_8)
                    } catch (e: Exception) {
                        Log.w(TAG, "decode text failed", e)
                        ""
                    }
                }
                applyText(text)
            }
            "E" -> performEnter()
            "GB" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "GH" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "GR" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "GN" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "G" -> {
                val fingers = parts.getOrNull(1)?.toIntOrNull() ?: 3
                val direction = parts.getOrNull(2)?.uppercase() ?: return
                handleMultiFingerGesture(fingers, direction)
            }
            "Z" -> {
                val dir = parts.getOrNull(1)?.uppercase() ?: return
                performZoom(dir == "I")
            }
        }
    }

    /** 双指捏合/张开：以当前光标为锚点在屏幕中心注入双指缩放手势 */
    private fun performZoom(zoomIn: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastZoomAt < 120L) return
        val cx = cursorX.coerceIn(0f, screenW.toFloat())
        val cy = cursorY.coerceIn(0f, screenH.toFloat())
        val baseFar = minOf(screenW, screenH) * 0.2f
        val maxHalf = minOf(cy, screenH - cy)
        val far = baseFar.coerceAtMost(maxHalf).coerceAtLeast(24f * density)
        val near = far * 0.42f
        val startOffset = if (zoomIn) near else far
        val endOffset = if (zoomIn) far else near
        val duration = 260L
        val path1 = Path().apply {
            moveTo(cx, (cy - startOffset).coerceAtLeast(0f))
            lineTo(cx, (cy - endOffset).coerceAtLeast(0f))
        }
        val path2 = Path().apply {
            moveTo(cx, (cy + startOffset).coerceAtMost(screenH.toFloat()))
            lineTo(cx, (cy + endOffset).coerceAtMost(screenH.toFloat()))
        }
        val ok = try {
            dispatchGesture(
                GestureDescription.Builder()
                    .addStroke(StrokeDescription(path1, 0, duration))
                    .addStroke(StrokeDescription(path2, 0, duration))
                    .build(),
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        wakeCursor()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        wakeCursor()
                    }
                },
                null
            )
        } catch (e: Exception) {
            AppLog.w("Gesture", "双指缩放手势派发异常", e)
            false
        }
        if (!ok) {
            AppLog.w("Gesture", "双指缩放手势派发失败")
            wakeCursor()
            return
        }
        lastZoomAt = now
        wakeCursor()
        AppLog.i("Gesture", if (zoomIn) "双指放大" else "双指缩小")
    }

    private fun handleMultiFingerGesture(fingers: Int, direction: String) {
        when (direction) {
            "U" -> {
                if (fingers >= 4) {
                    AppLog.i("Gesture", "${fingers}指上滑 -> 返回桌面")
                    performGlobalAction(GLOBAL_ACTION_HOME)
                } else {
                    AppLog.i("Gesture", "${fingers}指上滑 -> 多任务")
                    performGlobalAction(GLOBAL_ACTION_RECENTS)
                }
            }
            "L", "R" -> {
                val dirLabel = if (direction == "L") "左" else "右"
                AppLog.i("Gesture", "${fingers}指${dirLabel}滑 -> 切换应用")
                performQuickSwitch(if (direction == "L") -1f else 1f)
            }
            "D" -> {
                AppLog.i("Gesture", "${fingers}指下滑 -> 收起后台应用")
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }
    }

    /** 模拟系统手势导航：在屏幕底部边缘横向滑动切换应用（与平板原生操作一致） */
    private fun performQuickSwitch(sign: Float) {
        val y = (screenH - 1f).coerceAtLeast(0f)
        val startX = screenW / 2f
        val endX = (startX + sign * screenW * 0.32f).coerceIn(0f, screenW.toFloat())
        val duration = 240L
        val path = Path()
        path.moveTo(startX, y)
        path.lineTo(endX, y)
        val ok = try {
            dispatchGesture(
                GestureDescription.Builder()
                    .addStroke(StrokeDescription(path, 0, duration))
                    .build(),
                null,
                null
            )
        } catch (e: Exception) {
            AppLog.w("Gesture", "底部快切手势派发异常", e)
            false
        }
        if (!ok) {
            AppLog.w("Gesture", "底部快切手势派发失败，退回最近任务")
            performGlobalAction(GLOBAL_ACTION_RECENTS)
        }
    }

    // ---------------- 键盘文字输入 ----------------

    private fun findFocusedInput(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    }

    /** 优先使用当前聚焦的可编辑节点；否则在窗口树里寻找可编辑输入框（兼容部分自绘/隐藏输入框的应用） */
    private fun findEditableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var firstEditable: AccessibilityNodeInfo? = null
        var visited = 0
        while (queue.isNotEmpty() && visited < 1500) {
            visited++
            val node = queue.removeFirst()
            if (node.isEditable) {
                if (node.isFocused) return node
                if (firstEditable == null) firstEditable = node
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                queue.add(child)
            }
        }
        return firstEditable
    }

    private fun applyText(text: String) {
        // 输入法通道优先：可兼容向日葵/ToDesk 等远控软件
        val ime = TouchpadImeService.instance
        if (ime != null && ime.hasInputConnection()) {
            ime.applyMirroredText(text)
            return
        }
        val node = findEditableNode() ?: return
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun performEnter() {
        val ime = TouchpadImeService.instance
        if (ime != null && ime.hasInputConnection()) {
            ime.sendEnter()
            return
        }
        val node = findEditableNode() ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
            if (node.actionList.contains(action) && node.performAction(action.id)) return
        }
        if (node.isEditable) {
            val current = node.text?.toString() ?: ""
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, current + "\n")
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
    }

    private fun clampCursor() {
        cursorX = cursorX.coerceIn(0f, screenW.toFloat())
        cursorY = cursorY.coerceIn(0f, screenH.toFloat())
    }

    private fun moveCursor(dxDp: Float, dyDp: Float) {
        cursorX += dxDp * density * MOVE_GAIN
        cursorY += dyDp * density * MOVE_GAIN
        clampCursor()
        if (overlay.isVisible) overlay.moveTo(cursorX, cursorY)
        if (dragActive) checkEdgeNavigation()
    }

    // ---------------- 点击 ----------------

    private fun click(right: Boolean) {
        if (dragActive) return
        if (clickInFlight || scrollInFlight) return
        clickRight = right
        clickInFlight = true
        refreshOverlayMode()

        val path = Path()
        path.moveTo(cursorX, cursorY)
        path.lineTo(cursorX + 0.5f, cursorY + 0.5f)
        // 右键用长按模拟
        val duration = if (right) 700L else 40L
        val stroke = StrokeDescription(path, 0, duration)
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    clickInFlight = false
                    refreshOverlayMode()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    clickInFlight = false
                    refreshOverlayMode()
                }
            },
            null
        )
        if (!ok) {
            AppLog.w("Gesture", "点击手势派发失败")
            clickInFlight = false
            refreshOverlayMode()
        }
    }

    // ---------------- 滚动 ----------------

    private fun scroll(dx: Float, dy: Float) {
        if (dragActive) return
        scrollAccumXDp += dx
        scrollAccumDp += dy
        flushScroll()
    }

    private fun flushScroll() {
        if (scrollInFlight || clickInFlight || dragActive || dragStarted) return
        if (abs(scrollAccumDp) < 0.12f && abs(scrollAccumXDp) < 0.12f) return

        val horizontal = abs(scrollAccumXDp) > abs(scrollAccumDp)
        val accum = if (horizontal) scrollAccumXDp else scrollAccumDp
        if (abs(accum) < 0.12f) return

        val rawDistPx = accum * density * SCROLL_GAIN
        if (abs(rawDistPx) < 0.2f) return

        val distPx = if (horizontal) {
            rawDistPx.coerceIn(-screenW * 0.5f, screenW * 0.5f)
        } else {
            rawDistPx.coerceIn(-screenH * 0.5f, screenH * 0.5f)
        }

        // 只有真正派发手势时才清空累计，避免小位移被反复丢弃。
        scrollAccumDp = 0f
        scrollAccumXDp = 0f

        // 系统要等手势越过 touch slop 才开始滚动，这里把手势路径补长一个 slop，
        // 让缓慢滑动也能持续滚动，不会等到累积较大后突然跳一下。
        val gestureDir = if (distPx >= 0f) 1f else -1f
        val gestureDistPx = gestureDir * (abs(distPx) + scrollTouchSlopPx + 1f)

        scrollIndicatorActive = true
        scrollIndicatorHorizontal = horizontal
        refreshOverlayMode()
        handler.removeCallbacks(clearScrollIndicator)
        handler.postDelayed(clearScrollIndicator, 220L)

        scrollInFlight = true
        // 以当前光标位置为中心注入滑动手势，而不是屏幕正中间
        val path = Path()
        if (horizontal) {
            val startX: Float
            val endX: Float
            var sx = cursorX - gestureDistPx / 2f
            var ex = cursorX + gestureDistPx / 2f
            if (sx < 0f) {
                val shift = -sx
                sx = 0f
                ex = (ex + shift).coerceAtMost(screenW.toFloat())
            }
            if (ex > screenW) {
                val shift = ex - screenW
                ex = screenW.toFloat()
                sx = (sx - shift).coerceAtLeast(0f)
            }
            startX = sx
            endX = ex
            path.moveTo(startX, cursorY)
            path.lineTo(endX, cursorY)
        } else {
            var startY = cursorY - gestureDistPx / 2f
            var endY = cursorY + gestureDistPx / 2f
            if (startY < 0f) {
                val shift = -startY
                startY = 0f
                endY = (endY + shift).coerceAtMost(screenH.toFloat())
            }
            if (endY > screenH) {
                val shift = endY - screenH
                endY = screenH.toFloat()
                startY = (startY - shift).coerceAtLeast(0f)
            }
            path.moveTo(cursorX, startY)
            path.lineTo(cursorX, endY)
        }
        val duration = (60f + abs(gestureDistPx) / density * 0.9f).toLong().coerceIn(60L, 180L)
        val stroke = StrokeDescription(path, 0, duration)
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    scrollInFlight = false
                    flushScroll()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    scrollInFlight = false
                    flushScroll()
                }
            },
            null
        )
        if (!ok) {
            AppLog.w("Gesture", "滚动手势派发失败")
            scrollInFlight = false
        }
    }

    // ---------------- 拖拽 ----------------

    // 关键：始终只允许一个手势分段在途，下一段在当前段完成回调里立即派发，
    // 并且每段都使用最新光标位置。旧实现每 50ms 派发一段 150ms 的手势，
    // 手势会在系统里持续堆积，导致拖拽时间越长越不跟手。
    private val dragTick = Runnable { dispatchDragSegment() }

    private fun dispatchDragSegment() {
        if (!dragActive) {
            if (dragEnding) dispatchDragEnd()
            return
        }
        if (edgePending) return
        if (dragInFlight) return
        if (clickInFlight || scrollInFlight) {
            handler.postDelayed(dragTick, DRAG_RETRY_DELAY)
            return
        }
        if (!dragStarted) {
            if (!startDragStroke()) {
                if (!edgePending) handler.postDelayed(dragTick, DRAG_RETRY_DELAY)
            }
            return
        }
        val prev = dragStroke ?: return
        val holding = SystemClock.uptimeMillis() < dragHoldUntil
        val path = Path()
        path.moveTo(dragLastX, dragLastY)
        var endX: Float
        var endY: Float
        if (holding) {
            // 保持在按下位置，等待系统长按识别
            endX = dragLastX + 0.01f
            endY = dragLastY + 0.01f
            path.lineTo(endX, endY)
        } else {
            val tx = strokePointX()
            val ty = strokePointY()
            val moved = hypot((tx - dragLastX).toDouble(), (ty - dragLastY).toDouble()) > 0.01
            if (moved) {
                endX = tx
                endY = ty
            } else {
                endX = dragLastX + 0.01f
                endY = dragLastY + 0.01f
            }
            path.lineTo(endX, endY)
        }
        val next = try {
            prev.continueStroke(path, 0, DRAG_SEGMENT_DURATION, true)
        } catch (e: Exception) {
            Log.w(TAG, "continueStroke failed", e)
            AppLog.w("Gesture", "拖拽续接失败", e)
            null
        }
        if (next == null) {
            resetDragState()
            return
        }
        dragStroke = next
        dragLastX = endX
        dragLastY = endY
        if (dispatchDragStroke(next)) {
            // dispatched
        } else {
            dragStarted = false
            dragStroke = null
            handler.postDelayed(dragTick, DRAG_RETRY_DELAY)
        }
    }

    private fun startDragStroke(): Boolean {
        dragStarted = true
        dragStroke = null
        // 无论是否因系统取消而重新注入，起点都必须保持在最初的按下位置，
        // 否则拖拽/文本选中的起点会漂移到当前光标位置
        val tx = dragAnchorX
        val ty = dragAnchorY
        dragLastX = tx
        dragLastY = ty
        val path = Path()
        path.moveTo(tx, ty)
        path.lineTo(tx + 0.01f, ty + 0.01f)
        val stroke = StrokeDescription(path, 0, DRAG_SEGMENT_DURATION, true)
        dragStroke = stroke
        val ok = dispatchDragStroke(stroke)
        if (!ok) {
            dragStarted = false
            dragStroke = null
            if (edgeNativeActive) {
                // 无法注入原生手势时退回松开触发模式
                edgeNativeActive = false
                edgePending = true
                edgeStartX = cursorX
                edgeStartY = cursorY
            }
        }
        return ok
    }

    private fun strokePointX(): Float =
        if (edgeNativeActive) (edgeAnchorX + (cursorX - edgeStartX)).coerceIn(0f, screenW.toFloat()) else cursorX

    private fun strokePointY(): Float =
        if (edgeNativeActive) (edgeAnchorY + (cursorY - edgeStartY)).coerceIn(0f, screenH.toFloat()) else cursorY

    private fun dispatchDragStroke(stroke: StrokeDescription): Boolean {
        dragInFlight = true
        val seq = ++dragSeq
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    onDragSegmentFinished(seq)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (seq != dragSeq) return
                    dragInFlight = false
                    if (edgeNativeActive) {
                        // 系统已接管为原生边缘手势，直接结束注入，后续由系统处理
                        AppLog.i("Gesture", "边缘手势已交由系统原生处理")
                        resetDragState()
                        return
                    }
                    // 被系统取消后重新按下，恢复到当前光标位置
                    dragStarted = false
                    dragStroke = null
                    if (dragActive) {
                        handler.postDelayed(dragTick, DRAG_RETRY_DELAY)
                    } else if (dragEnding) {
                        resetDragState()
                    }
                }
            },
            null
        )
        if (!ok) {
            dragInFlight = false
            if (!dragActive && !dragEnding) resetDragState()
        } else {
            // 兜底：极端情况下回调丢失时也能继续推进
            handler.postDelayed({
                if (seq == dragSeq && dragInFlight) {
                    onDragSegmentFinished(seq)
                }
            }, DRAG_SEGMENT_DURATION + 250L)
        }
        return ok
    }

    private fun onDragSegmentFinished(seq: Int) {
        if (seq != dragSeq || !dragInFlight) return
        dragInFlight = false
        if (dragEnding) {
            dispatchDragEnd()
        } else if (dragActive) {
            // 立即开始下一段，不额外等待固定周期
            handler.post { dispatchDragSegment() }
        } else {
            resetDragState()
        }
    }

    private fun dispatchDragEnd() {
        if (dragInFlight) return
        if (!dragStarted || dragStroke == null) {
            resetDragState()
            return
        }
        dragEnding = false
        val tx = strokePointX()
        val ty = strokePointY()
        val path = Path()
        path.moveTo(dragLastX, dragLastY)
        val moved = hypot((tx - dragLastX).toDouble(), (ty - dragLastY).toDouble()) > 0.01
        if (moved) {
            path.lineTo(tx, ty)
        } else {
            path.lineTo(tx + 0.01f, ty + 0.01f)
        }
        val end = try {
            dragStroke!!.continueStroke(path, 0, 24, false)
        } catch (e: Exception) {
            Log.w(TAG, "continueStroke end failed", e)
            null
        }
        if (end != null) {
            dispatchGesture(
                GestureDescription.Builder().addStroke(end).build(),
                null,
                null
            )
        }
        resetDragState()
    }

    private fun resetDragState() {
        handler.removeCallbacks(dragTick)
        dragActive = false
        dragStarted = false
        dragStroke = null
        dragInFlight = false
        dragEnding = false
        dragSeq++
        edgePending = false
        edgeLeft = false
        edgeRight = false
        edgeBottom = false
        edgeNavArmed = false
        edgeNavAction = 0
        edgeNavLabel = ""
        edgeNativeActive = false
        dragHoldUntil = 0L
        refreshOverlayMode()
    }

    private fun beginDrag() {
        if (dragActive) return
        resetDragState()
        dragActive = true
        dragLastX = cursorX
        dragLastY = cursorY
        dragAnchorX = cursorX
        dragAnchorY = cursorY
        dragHoldUntil = 0L
        val edgeZone = EDGE_ZONE_DP * density
        edgeLeft = cursorX <= edgeZone
        edgeRight = cursorX >= screenW - edgeZone
        edgeBottom = cursorY >= screenH - edgeZone
        if (edgeLeft || edgeRight || edgeBottom) {
            edgeStartX = cursorX
            edgeStartY = cursorY
            if (isGestureNavigation()) {
                // 手势导航：把真实触摸轨迹从屏幕边缘注入给系统，
                // 由系统原生处理最近任务/返回的跟手动画与回滑打断
                edgeNativeActive = true
                edgeAnchorX = when {
                    edgeBottom -> cursorX
                    edgeLeft -> 1f
                    else -> screenW - 1f
                }
                edgeAnchorY = if (edgeBottom) screenH - 1f else cursorY
                dragAnchorX = edgeAnchorX
                dragAnchorY = edgeAnchorY
                dragLastX = edgeAnchorX
                dragLastY = edgeAnchorY
                refreshOverlayMode()
                handler.post(dragTick)
                return
            }
            // 非手势导航：边缘长按先不注入拖拽，等待松开时触发系统动作
            edgePending = true
            refreshOverlayMode()
            return
        }
        refreshOverlayMode()
        // 普通拖拽需在注入的按下位置保持一段时间，等系统识别为长按后再移动，
        // 否则会被识别成滑动/滚动而不是拖动图标、文本或窗口
        dragHoldUntil = SystemClock.uptimeMillis() +
            maxOf(ViewConfiguration.getLongPressTimeout().toLong() + 250L, 650L)
        handler.post(dragTick)
    }

    private fun isGestureNavigation(): Boolean {
        return try {
            val mode = Settings.Secure.getInt(contentResolver, "navigation_mode", -1)
            // 部分定制系统没有该字段，默认按手势导航处理
            mode == -1 || mode == 2
        } catch (_: Exception) {
            true
        }
    }

    private fun checkEdgeNavigation() {
        if (!dragActive || !edgePending) return
        val dx = cursorX - edgeStartX
        val dy = cursorY - edgeStartY
        val navDist = EDGE_NAV_DISTANCE_DP * density
        val horizontalEdge = edgeLeft || edgeRight
        val inwardX = when {
            edgeLeft -> dx
            edgeRight -> -dx
            else -> 0f
        }
        val inwardY = if (edgeBottom) -dy else 0f
        val towardBack = horizontalEdge && inwardX > 0f && inwardX >= abs(dy) * 0.7f
        val towardRecents = edgeBottom && inwardY > 0f && inwardY >= abs(dx) * 0.7f

        // 已进入导航就绪状态：达到触发距离后不立即执行，
        // 等手指松开时再触发；期间滑回边缘或反向滑动则取消（接近系统原生手势）
        if (edgeNavArmed) {
            val inward = if (edgeNavAction == GLOBAL_ACTION_RECENTS) inwardY else inwardX
            val along = if (edgeNavAction == GLOBAL_ACTION_RECENTS) abs(dx) else abs(dy)
            val stillValid = inward >= navDist * 0.5f && inward >= along * 0.7f
            if (!stillValid) {
                edgeNavArmed = false
                edgeNavAction = 0
                edgeNavLabel = ""
                AppLog.i("Gesture", "边缘手势回滑取消")
            }
            return
        }

        if (towardBack && inwardX >= navDist) {
            armEdgeNav(GLOBAL_ACTION_BACK, "返回")
            return
        }
        if (towardRecents && inwardY >= navDist) {
            armEdgeNav(GLOBAL_ACTION_RECENTS, "最近任务")
            return
        }
        // 沿边缘移动或方向明显不是导航手势时，转为普通拖拽
        val moved = hypot(dx.toDouble(), dy.toDouble())
        if (!towardBack && !towardRecents && moved >= navDist * 0.75f) {
            startDeferredDrag()
        }
    }

    private fun armEdgeNav(action: Int, label: String) {
        edgeNavArmed = true
        edgeNavAction = action
        edgeNavLabel = label
        AppLog.i("Gesture", "边缘拖动就绪，松开触发$label")
    }

    private fun startDeferredDrag() {
        edgePending = false
        edgeLeft = false
        edgeRight = false
        edgeBottom = false
        dragLastX = cursorX
        dragLastY = cursorY
        handler.post(dragTick)
    }

    private fun triggerEdgeNav(action: Int, label: String) {
        edgePending = false
        resetDragState()
        AppLog.i("Gesture", "边缘手势触发$label")
        handler.postDelayed({
            if (!performGlobalAction(action)) {
                AppLog.w("Gesture", "边缘手势执行失败: $label")
            }
        }, 30L)
    }

    private fun finishDrag() {
        if (!dragActive) return
        if (edgePending) {
            val armed = edgeNavArmed
            val action = edgeNavAction
            val label = edgeNavLabel
            resetDragState()
            if (armed) {
                triggerEdgeNav(action, label)
            } else {
                AppLog.i("Gesture", "边缘手势取消（未达到触发位置）")
            }
            return
        }
        dragActive = false
        dragEnding = true
        refreshOverlayMode()
        handler.removeCallbacks(dragTick)
        if (!dragInFlight) {
            dispatchDragEnd()
        }
    }

    private fun endDragImmediately() {
        resetDragState()
    }
}
