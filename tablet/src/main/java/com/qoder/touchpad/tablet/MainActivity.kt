package com.qoder.touchpad.tablet

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {

    private lateinit var accessStatus: TextView
    private lateinit var connStatus: TextView
    private lateinit var ipText: TextView
    private lateinit var netHint: TextView
    private lateinit var imeStatus: TextView
    private lateinit var batteryStatus: TextView

    private var colorOk = 0
    private var colorWarn = 0
    private var colorSecondary = 0
    private lateinit var updateController: UpdateController

    private val handler = Handler(Looper.getMainLooper())
    private val refreshTask = object : Runnable {
        override fun run() {
            refreshState()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppLog.init(this)
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        AppLog.i("App", "平板端界面启动 v$versionName")
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("light_theme", false)) {
            setTheme(R.style.Theme_Tablet_Light)
        }
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        colorOk = themeColor(R.attr.cOk, 0xFF4ADE80.toInt())
        colorWarn = themeColor(R.attr.cWarn, 0xFFFBBF24.toInt())
        colorSecondary = themeColor(R.attr.cTextSecondary, 0xFF9AA9BC.toInt())

        accessStatus = findViewById(R.id.accessStatus)
        connStatus = findViewById(R.id.connStatus)
        ipText = findViewById(R.id.ipText)
        netHint = findViewById(R.id.netHint)
        imeStatus = findViewById(R.id.imeStatus)
        batteryStatus = findViewById(R.id.batteryStatus)
        val openAccessBtn = findViewById<Button>(R.id.openAccessBtn)
        val openImeBtn = findViewById<Button>(R.id.openImeBtn)
        val pickImeBtn = findViewById<Button>(R.id.pickImeBtn)
        val themeBtn = findViewById<View>(R.id.themeBtn)

        themeBtn.setOnClickListener { toggleTheme() }

        findViewById<Button>(R.id.logBtn).setOnClickListener { showLogDialog() }
        updateController = UpdateController(this, "tablet")
        val updateBtn = findViewById<Button>(R.id.updateBtn)
        updateBtn.setOnClickListener { updateController.checkForUpdate() }
        updateBtn.setOnLongClickListener {
            updateController.editSource()
            true
        }

        findViewById<Button>(R.id.batteryBtn).setOnClickListener {
            requestIgnoreBatteryOptimization()
        }

        openAccessBtn.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
            }
        }

        openImeBtn.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            } catch (_: Exception) {
            }
        }
        pickImeBtn.setOnClickListener {
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            } catch (_: Exception) {
            }
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun showLogDialog() {
        val d = resources.displayMetrics.density
        val light = getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("light_theme", false)
        val textColor = themeColor(
            R.attr.cTextPrimary,
            if (light) 0xFF0F2237.toInt() else 0xFFE5EDF5.toInt()
        )
        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card_bg)
            setPadding((18 * d).toInt(), (16 * d).toInt(), (18 * d).toInt(), (14 * d).toInt())
        }
        val title = TextView(this).apply {
            text = "运行日志"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textColor)
        }
        root.addView(title)
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = AppLog.read().ifEmpty { "（暂无日志）" }
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setTextColor(textColor)
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            setBackgroundColor(if (light) 0x0D0F2237 else 0x14FFFFFF)
        }
        scroll.addView(tv, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val screenH = resources.displayMetrics.heightPixels
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (screenH * 0.55f).toInt()
        ).apply { topMargin = (8 * d).toInt() })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (10 * d).toInt(), 0, 0)
        }
        fun addBtn(label: String, onClick: () -> Unit) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                minWidth = 0
                minimumWidth = 0
                minimumHeight = 0
                setBackgroundResource(R.drawable.btn_secondary)
                setTextColor(textColor)
                setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (36 * d).toInt()
            ).apply { marginStart = (8 * d).toInt() }
            row.addView(b, lp)
        }
        addBtn("复制全部") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("touchpad_log", AppLog.read()))
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
        }
        addBtn("清空") {
            AppLog.clear()
            tv.text = "（暂无日志）"
        }
        addBtn("关闭") { dialog.dismiss() }
        root.addView(row)
        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setDimAmount(if (light) 0f else 0.35f)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9f).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun toggleTheme() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val light = !prefs.getBoolean("light_theme", false)
        prefs.edit().putBoolean("light_theme", light).apply()
        recreate()
    }

    private fun themeColor(attrRes: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attrRes, tv, true)) return fallback
        return if (tv.resourceId != 0) getColor(tv.resourceId) else tv.data
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshTask)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshTask)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        val services = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?: return false
        val target = MouseAccessibilityService::class.java.name
        return services.any { it.resolveInfo?.serviceInfo?.name == target }
    }

    private fun requestIgnoreBatteryOptimization() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "已忽略电池优化", Toast.LENGTH_SHORT).show()
                return
            }
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    private fun refreshState() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                batteryStatus.text = "后台保活：已忽略电池优化"
                batteryStatus.setTextColor(colorOk)
            } else {
                batteryStatus.text = "后台保活：未忽略电池优化（后台容易断联）"
                batteryStatus.setTextColor(colorWarn)
            }
        } catch (_: Exception) {
        }
        val enabled = isAccessibilityEnabled()
        if (enabled) {
            accessStatus.text = "无障碍服务：已开启"
            accessStatus.setTextColor(colorOk)
        } else {
            accessStatus.text = "无障碍服务：未开启"
            accessStatus.setTextColor(colorWarn)
        }

        // 触摸板键盘状态
        val imeEnabled = isImeEnabled()
        val imeSelected = isImeSelected()
        when {
            !imeEnabled -> {
                imeStatus.text = "触摸板键盘：未启用"
                imeStatus.setTextColor(colorSecondary)
            }
            !imeSelected -> {
                imeStatus.text = "触摸板键盘：已启用，但未设为当前输入法（不影响正常打字）"
                imeStatus.setTextColor(colorSecondary)
            }
            TouchpadImeService.instance?.hasInputConnection() == true -> {
                imeStatus.text = "触摸板键盘：已启用，正在输入"
                imeStatus.setTextColor(colorOk)
            }
            else -> {
                imeStatus.text = "触摸板键盘：当前输入法（会替代系统键盘，正常打字请切换回）"
                imeStatus.setTextColor(colorWarn)
            }
        }

        val addresses = localAddresses()
        if (addresses.isEmpty()) {
            ipText.text = "未检测到局域网地址"
            netHint.text = "请先连接 Wi-Fi，或打开手机热点让平板连接"
        } else {
            ipText.text = addresses.joinToString("\n") { "$it:${MouseAccessibilityService.PORT}" }
            netHint.text = "在手机端输入上面任一地址"
        }

        when {
            !enabled -> {
                connStatus.text = "等待开启无障碍服务"
                connStatus.setTextColor(colorSecondary)
            }
            !MouseAccessibilityService.serviceRunning -> {
                connStatus.text = "服务未运行，请尝试关闭再开启无障碍服务"
                connStatus.setTextColor(colorWarn)
            }
            MouseAccessibilityService.clientConnected -> {
                val addr = MouseAccessibilityService.clientAddress ?: ""
                connStatus.text = "已连接手机：$addr"
                connStatus.setTextColor(colorOk)
            }
            else -> {
                connStatus.text = "服务运行中，等待手机连接…"
                connStatus.setTextColor(colorSecondary)
            }
        }
    }

    private fun isImeEnabled(): Boolean {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
        val cls = TouchpadImeService::class.java.name
        return imm.enabledInputMethodList.any { it.packageName == packageName && it.serviceInfo.name == cls }
    }

    private fun isImeSelected(): Boolean {
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: return false
        return current.startsWith(packageName) && current.contains("TouchpadImeService")
    }

    private fun localAddresses(): List<String> {
        val found = mutableListOf<Pair<Int, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        val rank = if (addr.isSiteLocalAddress) 0 else 1
                        found.add(rank to host)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return found.sortedBy { it.first }.map { it.second }.distinct()
    }
}
