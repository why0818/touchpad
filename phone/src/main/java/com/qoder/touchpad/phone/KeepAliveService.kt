package com.qoder.touchpad.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * 前台保活服务：让触摸板连接在切到后台后继续存活，避免返回应用时需要重连。
 */
class KeepAliveService : Service() {

    companion object {
        const val ACTION_START = "com.qoder.touchpad.phone.action.START"
        const val ACTION_STOP = "com.qoder.touchpad.phone.action.STOP"
        private const val CHANNEL_ID = "touchpad_connection"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            try {
                val i = Intent(context, KeepAliveService::class.java).setAction(ACTION_START)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, KeepAliveService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    private val stateListener = object : TouchConnection.Listener {
        override fun onStateChanged(
            state: TouchConnection.State,
            message: String?,
            host: String,
            port: Int
        ) {
            if (state == TouchConnection.State.DISCONNECTED) {
                stopSelf()
                return
            }
            updateNotification(state, host, port)
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        AppLog.i("KeepAlive", "保活服务启动")
        createChannel()
        TouchConnection.addListener(stateListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        updateNotification(TouchConnection.state, TouchConnection.host, TouchConnection.port)
        return START_STICKY
    }

    override fun onDestroy() {
        AppLog.i("KeepAlive", "保活服务停止")
        TouchConnection.removeListener(stateListener)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "触摸板连接",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
        )
    }

    private fun startForegroundCompat() {
        val notify = buildNotification(TouchConnection.state, TouchConnection.host, TouchConnection.port)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notify, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notify)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notify)
            } catch (_: Exception) {
            }
        }
    }

    private fun updateNotification(state: TouchConnection.State, host: String, port: Int) {
        val text = when (state) {
            TouchConnection.State.CONNECTED -> "已连接 $host:$port"
            TouchConnection.State.CONNECTING -> "正在连接 $host:$port …"
            TouchConnection.State.DISCONNECTED -> "未连接"
        }
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(state, host, port))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(state: TouchConnection.State, host: String, port: Int): Notification {
        val text = when (state) {
            TouchConnection.State.CONNECTED -> "已连接 $host:$port"
            TouchConnection.State.CONNECTING -> "正在连接 $host:$port …"
            TouchConnection.State.DISCONNECTED -> "未连接"
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("智慧触控")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
