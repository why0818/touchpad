package com.qoder.touchpad.phone

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var ipInput: EditText
    private lateinit var portInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var statusText: TextView
    private lateinit var sensSeek: SeekBar
    private lateinit var sensValue: TextView
    private lateinit var touchpad: TouchpadView
    private var touchpadContainer: View? = null
    private var scrollStrip: ScrollStripView? = null
    private var scrollStripLeft: ScrollStripView? = null
    private var scrollStripLabel: TextView? = null
    private var scrollStripEnabled = true

    private lateinit var keyboardBtn: Button
    private lateinit var keyboardPanel: View
    private lateinit var textInput: EditText
    private lateinit var themeBtn: View
    private lateinit var settingsHeader: View
    private lateinit var settingsContent: View
    private lateinit var settingsChevron: View
    private lateinit var settingsSummary: TextView
    private lateinit var systemRow: View

    private var sensitivity = 2.0f

    private var suppressText = false
    private var lastSentText: String? = null

    private var settingsExpanded = true
    private var landscapeMode = 0 // 0=触摸板右侧（默认）, 1=触摸板左侧, 2=全屏
    private var leftPane: View? = null
    private var rightPane: View? = null
    private var layoutFiveDone = false
    private var layoutTenDone = false
    private var layoutGestureConsuming = false
    private var appliedLayoutKey = -1
    private var discovering = false
    private var keyboardVisible = false
    private var imeVisible = false
    private var statusMessage = "未连接"
    private var statusColor = 0
    private var imeListenerAttached = false

    private var colorSecondary = 0
    private var colorOk = 0
    private var colorError = 0
    private var colorWarn = 0
    private lateinit var updateController: UpdateController

    private val handler = Handler(Looper.getMainLooper())

    private val connectionListener = object : TouchConnection.Listener {
        override fun onStateChanged(
            state: TouchConnection.State,
            message: String?,
            host: String,
            port: Int
        ) {
            renderConnectionState(state, message, host, port)
        }
    }

    private val commitCheck = Runnable {
        val s = textInput.text
        if (BaseInputConnection.getComposingSpanStart(s) < 0) {
            sendText(s.toString())
        }
    }

    private val textWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

        override fun afterTextChanged(s: Editable?) {
            if (suppressText || s == null) return
            if (BaseInputConnection.getComposingSpanStart(s) >= 0) {
                // 输入法正在组词，稍后确认
                handler.removeCallbacks(commitCheck)
                handler.postDelayed(commitCheck, 250)
                return
            }
            sendText(s.toString())
        }
    }

    private val settingsWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            updateSettingsSummary()
        }
    }

    private val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        val decor = window.decorView
        val rect = Rect()
        decor.getWindowVisibleDisplayFrame(rect)
        val screenHeight = decor.height
        if (screenHeight <= 0) return@OnGlobalLayoutListener
        val hidden = screenHeight - rect.bottom
        val threshold = maxOf(
            (screenHeight * 0.15f).toInt(),
            (120 * resources.displayMetrics.density).toInt()
        )
        val visible = hidden > threshold
        if (visible == imeVisible) return@OnGlobalLayoutListener
        imeVisible = visible
        if (keyboardVisible && !visible) {
            // 系统输入法被收起，自动回到鼠标操作模式
            setKeyboardPanelVisible(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppLog.init(this)
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        AppLog.i("App", "手机端启动 v$versionName")
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("light_theme", false)) {
            setTheme(R.style.Theme_Phone_Light)
        }
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        colorSecondary = themeColor(R.attr.cTextSecondary, 0xFF9AA9BC.toInt())
        colorOk = themeColor(R.attr.cOk, 0xFF4ADE80.toInt())
        colorError = themeColor(R.attr.cError, 0xFFF87171.toInt())
        colorWarn = themeColor(R.attr.cWarn, 0xFFFBBF24.toInt())
        statusColor = colorSecondary

        sensitivity = prefs.getFloat("sens", 2.0f).coerceIn(0.5f, 5.0f)
        bindViews(null)
        window.decorView.viewTreeObserver.addOnGlobalLayoutListener(globalLayoutListener)
        imeListenerAttached = true
    }

    override fun onStart() {
        super.onStart()
        TouchConnection.addListener(connectionListener)
        maybeAutoConnect()
    }

    override fun onStop() {
        TouchConnection.removeListener(connectionListener)
        super.onStop()
    }

    private fun maybeAutoConnect() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("auto_connect", false)) return
        val host = ipInput.text.toString().trim()
        val port = portInput.text.toString().toIntOrNull() ?: return
        if (host.isEmpty() || port !in 1..65535) return
        val wasActive = TouchConnection.isActive
        TouchConnection.ensureConnected(host, port)
        if (!wasActive) {
            KeepAliveService.start(this)
        }
    }

    private fun renderConnectionState(
        state: TouchConnection.State,
        message: String?,
        host: String,
        port: Int
    ) {
        when (state) {
            TouchConnection.State.CONNECTED -> {
                updateUi(true)
                setStatus("已连接 $host:$port", colorOk)
                setSettingsExpanded(false)
            }
            TouchConnection.State.CONNECTING -> {
                updateUi(true)
                val label = if (!message.isNullOrEmpty()) {
                    "$message，正在重连…"
                } else {
                    "正在连接 $host:$port ..."
                }
                setStatus(label, if (message.isNullOrEmpty()) colorSecondary else colorWarn)
            }
            TouchConnection.State.DISCONNECTED -> {
                updateUi(false)
                setStatus(message ?: "未连接", colorSecondary)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val keptText = if (keyboardVisible) textInput.text.toString() else ""
        savePrefs()
        imeVisible = false
        setContentView(R.layout.activity_main)
        bindViews(keptText)
    }

    private fun bindViews(restoredText: String?) {
        ipInput = findViewById(R.id.ipInput)
        portInput = findViewById(R.id.portInput)
        connectBtn = findViewById(R.id.connectBtn)
        statusText = findViewById(R.id.statusText)
        sensSeek = findViewById(R.id.sensSeek)
        sensValue = findViewById(R.id.sensValue)
        touchpad = findViewById(R.id.touchpad)
        touchpadContainer = findViewById<View?>(R.id.touchpadContainer)
        scrollStrip = findViewById<ScrollStripView?>(R.id.scrollStrip)
        scrollStripLeft = findViewById<ScrollStripView?>(R.id.scrollStripLeft)
        scrollStripLeft?.alignLeft = true
        scrollStripLabel = findViewById<TextView?>(R.id.scrollStripLabel)
        leftPane = findViewById<View?>(R.id.leftPane)
        rightPane = findViewById(R.id.rightPane)
        appliedLayoutKey = -1

        keyboardBtn = findViewById(R.id.keyboardBtn)
        keyboardPanel = findViewById(R.id.keyboardPanel)
        textInput = findViewById(R.id.textInput)
        val enterBtn = findViewById<Button>(R.id.enterBtn)
        val clearTextBtn = findViewById<Button>(R.id.clearTextBtn)

        themeBtn = findViewById(R.id.themeBtn)
        settingsHeader = findViewById(R.id.settingsHeader)
        settingsContent = findViewById(R.id.settingsContent)
        settingsChevron = findViewById(R.id.settingsChevron)
        settingsSummary = findViewById(R.id.settingsSummary)
        systemRow = findViewById(R.id.systemRow)

        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        scrollStripEnabled = prefs.getBoolean("scroll_strip_enabled", true)
        ipInput.setText(prefs.getString("ip", ""))
        portInput.setText(prefs.getInt("port", TouchClient.DEFAULT_PORT).toString())
        sensSeek.progress = ((sensitivity - 0.5f) * 10f).toInt().coerceIn(0, 45)
        updateSensLabel()

        ipInput.addTextChangedListener(settingsWatcher)
        portInput.addTextChangedListener(settingsWatcher)

        sensSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                sensitivity = 0.5f + progress / 10f
                updateSensLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        connectBtn.setOnClickListener {
            if (TouchConnection.state != TouchConnection.State.DISCONNECTED) disconnect() else connect()
        }
        findViewById<Button?>(R.id.discoverBtn)?.setOnClickListener { discoverTablet() }


        // 系统操作（无障碍手势无法触发系统导航，使用全局动作）
        findViewById<View>(R.id.backBtn).setOnClickListener { TouchConnection.send("GB") }
        findViewById<View>(R.id.homeBtn).setOnClickListener { TouchConnection.send("GH") }
        findViewById<View>(R.id.recentsBtn).setOnClickListener { TouchConnection.send("GR") }
        findViewById<View>(R.id.notifBtn).setOnClickListener { TouchConnection.send("GN") }

        themeBtn.setOnClickListener { toggleTheme() }

        findViewById<View?>(R.id.scrollStripBtn)?.setOnClickListener {
            scrollStripEnabled = !scrollStripEnabled
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putBoolean("scroll_strip_enabled", scrollStripEnabled).apply()
            updateScrollStripVisibility()
        }
        val stripListener = object : ScrollStripView.Listener {
            override fun onScrollBy(dyDp: Float) {
                TouchConnection.send(String.format(Locale.US, "S %.2f 0.00", dyDp))
            }
        }
        scrollStrip?.listener = stripListener
        scrollStripLeft?.listener = stripListener
        updateScrollStripVisibility()

        findViewById<Button>(R.id.logBtn).setOnClickListener { showLogDialog() }
        updateController = UpdateController(this, "phone")
        val updateBtn = findViewById<Button>(R.id.updateBtn)
        updateBtn.setOnClickListener { updateController.checkForUpdate() }
        updateBtn.setOnLongClickListener {
            updateController.editSource()
            true
        }

        settingsHeader.setOnClickListener { setSettingsExpanded(!settingsExpanded) }

        touchpad.listener = object : TouchpadView.Listener {
            override fun onMove(dx: Float, dy: Float) {
                TouchConnection.send(String.format(Locale.US, "M %.2f %.2f", dx * sensitivity, dy * sensitivity))
            }

            override fun onTap() {
                TouchConnection.send("C")
            }

            override fun onRightTap() {
                TouchConnection.send("R")
            }

            override fun onScroll(dx: Float, dy: Float) {
                TouchConnection.send(String.format(Locale.US, "S %.2f %.2f", dy, dx))
            }

            override fun onDragDown() {
                TouchConnection.send("DN")
            }

            override fun onDragUp() {
                TouchConnection.send("UP")
            }

            override fun onMultiFingerGesture(fingers: Int, direction: String) {
                TouchConnection.send("G $fingers $direction")
            }

            override fun onPinch(zoomIn: Boolean) {
                TouchConnection.send(if (zoomIn) "Z I" else "Z O")
            }
        }

        // 键盘输入面板
        textInput.addTextChangedListener(textWatcher)
        keyboardBtn.setOnClickListener {
            setKeyboardPanelVisible(!keyboardVisible)
        }
        enterBtn.setOnClickListener {
            TouchConnection.send("E")
            clearTextInput(sendEmpty = false)
            lastSentText = ""
        }
        clearTextBtn.setOnClickListener { clearTextInput(sendEmpty = true) }

        updateSettingsSummary()
        setSettingsExpanded(settingsExpanded)
        setStatus(statusMessage, statusColor)
        renderConnectionState(TouchConnection.state, TouchConnection.lastError, TouchConnection.host, TouchConnection.port)
        applyKeyboardMode()

        if (keyboardVisible) {
            suppressText = true
            textInput.setText(restoredText ?: "")
            suppressText = false
            lastSentText = restoredText
            textInput.requestFocus()
            textInput.postDelayed({
                if (keyboardVisible) showIme()
            }, 150)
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

    private fun setSettingsExpanded(expanded: Boolean) {
        settingsExpanded = expanded
        settingsContent.visibility = if (expanded) View.VISIBLE else View.GONE
        settingsChevron.rotation = if (expanded) 180f else 0f
    }

    private fun updateSettingsSummary() {
        val host = ipInput.text.toString().trim()
        val port = portInput.text.toString().trim().ifEmpty { TouchClient.DEFAULT_PORT.toString() }
        settingsSummary.text = if (host.isEmpty()) "未设置平板地址" else "$host:$port"
    }

    private fun sendText(text: String) {
        if (text == lastSentText) return
        lastSentText = text
        val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        TouchConnection.send("T $b64")
    }

    private fun clearTextInput(sendEmpty: Boolean) {
        suppressText = true
        textInput.setText("")
        suppressText = false
        if (sendEmpty) {
            lastSentText = ""
            TouchConnection.send("T ")
        }
    }

    private fun showIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(textInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(textInput.windowToken, 0)
    }

    private fun updateScrollStripVisibility() {
        val portrait = resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        scrollStripLabel?.text = if (scrollStripEnabled) "侧边滚动条：开" else "侧边滚动条：关"
        val show = portrait && scrollStripEnabled && !keyboardVisible
        val vis = if (show) View.VISIBLE else View.GONE
        scrollStrip?.visibility = vis
        scrollStripLeft?.visibility = vis
        if (show) {
            scrollStrip?.wake()
            scrollStripLeft?.wake()
        }
    }

    private fun applyKeyboardMode() {
        keyboardPanel.visibility = if (keyboardVisible) View.VISIBLE else View.GONE
        touchpad.visibility = if (keyboardVisible) View.GONE else View.VISIBLE
        touchpadContainer?.visibility = if (keyboardVisible) View.GONE else View.VISIBLE
        updateScrollStripVisibility()
        val controlsVisibility = if (keyboardVisible) View.GONE else View.VISIBLE
        systemRow.visibility = controlsVisibility
        keyboardBtn.text = if (keyboardVisible) "收起" else "键盘"

        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val compact = keyboardVisible && landscape
        findViewById<View?>(R.id.keyboardHeader)?.visibility = if (compact) View.GONE else View.VISIBLE
        applyLandscapeMode()
    }

    private fun applyLandscapeMode() {
        if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) return
        val left = leftPane ?: return
        val right = rightPane ?: return
        val parent = left.parent as? LinearLayout ?: return
        val d = resources.displayMetrics.density
        val gap = (10 * d).toInt()

        val full = keyboardVisible || landscapeMode == 2
        val targetKey = if (full) 2 else landscapeMode
        val previousKey = appliedLayoutKey
        appliedLayoutKey = targetKey
        if (full) {
            left.visibility = View.GONE
            right.visibility = View.VISIBLE
            val lp = (right.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT)
            lp.width = 0
            lp.height = LinearLayout.LayoutParams.MATCH_PARENT
            lp.weight = 1f
            lp.marginStart = 0
            lp.marginEnd = 0
            right.layoutParams = lp
            if (previousKey != -1 && previousKey != targetKey) animateLayoutSwitch(left, right, true)
            return
        }

        left.visibility = View.VISIBLE
        right.visibility = View.VISIBLE
        val leftOnRight = landscapeMode == 1
        val first = if (leftOnRight) right else left
        val second = if (leftOnRight) left else right
        if (parent.indexOfChild(first) != 0 || parent.indexOfChild(second) != 1) {
            parent.removeView(first)
            parent.removeView(second)
            parent.addView(first, 0)
            parent.addView(second, 1)
        }

        val leftLp = (left.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT)
        val rightLp = (right.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT)
        leftLp.width = 0
        leftLp.height = LinearLayout.LayoutParams.MATCH_PARENT
        leftLp.weight = 0.3f
        leftLp.marginStart = 0
        leftLp.marginEnd = 0
        rightLp.width = 0
        rightLp.height = LinearLayout.LayoutParams.MATCH_PARENT
        rightLp.weight = 0.7f
        rightLp.marginStart = if (leftOnRight) 0 else gap
        rightLp.marginEnd = if (leftOnRight) gap else 0
        left.layoutParams = leftLp
        right.layoutParams = rightLp
        if (previousKey != -1 && previousKey != targetKey) animateLayoutSwitch(left, right, false)
    }

    private fun animateLayoutSwitch(left: View, right: View, full: Boolean) {
        left.animate().cancel()
        right.animate().cancel()
        left.alpha = 1f
        left.translationX = 0f
        left.scaleX = 1f
        left.scaleY = 1f
        right.alpha = 1f
        right.translationX = 0f
        right.scaleX = 1f
        right.scaleY = 1f
        val duration = 260L
        val interpolator = DecelerateInterpolator(1.6f)
        if (full) {
            right.alpha = 0.65f
            right.scaleX = 0.94f
            right.scaleY = 0.94f
            right.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(duration)
                .setInterpolator(interpolator)
                .start()
            return
        }
        val delta = resources.displayMetrics.widthPixels * 0.07f
        val offset = if (landscapeMode == 1) -delta else delta
        left.alpha = 0.7f
        left.translationX = -offset
        right.alpha = 0.7f
        right.translationX = offset
        left.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(duration)
            .setInterpolator(interpolator)
            .start()
        right.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(duration)
            .setInterpolator(interpolator)
            .start()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (!landscape) return super.dispatchTouchEvent(ev)
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            layoutFiveDone = false
            layoutTenDone = false
            layoutGestureConsuming = false
        }
        if (layoutGestureConsuming) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                layoutGestureConsuming = false
                layoutFiveDone = false
                layoutTenDone = false
            } else if (!layoutTenDone && ev.pointerCount >= 10) {
                layoutTenDone = true
                landscapeMode = if (landscapeMode == 2) 0 else 2
                cancelTouchAndApply()
            }
            return true
        }
        if (touchpad.visibility == View.VISIBLE &&
            (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_MOVE)
        ) {
            val count = ev.pointerCount
            if (count >= 5 && !layoutFiveDone) {
                layoutFiveDone = true
                var sumX = 0f
                for (i in 0 until count) sumX += ev.getX(i)
                val avgX = sumX / count
                val width = resources.displayMetrics.widthPixels
                landscapeMode = if (avgX < width / 2f) 1 else 0
                cancelTouchAndApply()
                return true
            }
            if (count >= 10 && !layoutTenDone) {
                layoutTenDone = true
                landscapeMode = if (landscapeMode == 2) 0 else 2
                cancelTouchAndApply()
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun cancelTouchAndApply() {
        layoutGestureConsuming = true
        touchpad.reset()
        applyLandscapeMode()
    }

    private fun setKeyboardPanelVisible(show: Boolean) {
        if (show == keyboardVisible) {
            if (show) showIme()
            return
        }
        keyboardVisible = show
        if (show) {
            suppressText = true
            textInput.setText("")
            suppressText = false
            lastSentText = null
            applyKeyboardMode()
            textInput.requestFocus()
            textInput.postDelayed({
                if (!keyboardVisible) return@postDelayed
                showIme()
            }, 120)
        } else {
            handler.removeCallbacks(commitCheck)
            hideIme()
            textInput.clearFocus()
            applyKeyboardMode()
        }
    }

    private fun updateSensLabel() {
        sensValue.text = String.format(Locale.US, "%.1fx", sensitivity)
    }

    private fun updateUi(connectingOrConnected: Boolean) {
        connectBtn.text = if (connectingOrConnected) "断开" else "连接"
        ipInput.isEnabled = !connectingOrConnected
        portInput.isEnabled = !connectingOrConnected
    }

    private fun setStatus(text: String, color: Int) {
        statusMessage = text
        statusColor = color
        statusText.text = text
        statusText.setTextColor(color)
    }

    private fun discoverTablet() {
        if (discovering) return
        discovering = true
        setStatus("正在搜索同一局域网/热点下的平板…", colorSecondary)
        Thread {
            val result = LanDiscovery.discover(TouchClient.DEFAULT_PORT)
            runOnUiThread {
                discovering = false
                if (result != null) {
                    ipInput.setText(result.host)
                    portInput.setText(result.port.toString())
                    updateSettingsSummary()
                    setStatus("已发现平板 ${result.host}:${result.port}", colorOk)
                    connect()
                } else {
                    setStatus("未找到平板，请确认平板已连接本机热点并开启无障碍服务", colorWarn)
                }
            }
        }.start()
    }

    private fun connect() {
        val host = ipInput.text.toString().trim()
        val port = portInput.text.toString().toIntOrNull()
        if (host.isEmpty()) {
            discoverTablet()
            return
        }
        if (port == null || port !in 1..65535) {
            setStatus("端口无效", colorWarn)
            setSettingsExpanded(true)
            return
        }

        savePrefs()
        AppLog.i("UI", "请求连接 $host:$port")
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean("auto_connect", true)
            .apply()
        hideKeyboard()
        touchpad.reset()
        updateUi(true)
        setStatus("正在连接 $host:$port ...", colorSecondary)
        TouchConnection.connect(host, port)
        KeepAliveService.start(this)
    }

    private fun disconnect() {
        AppLog.i("UI", "用户断开连接")
        touchpad.reset()
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean("auto_connect", false)
            .apply()
        TouchConnection.disconnect()
        KeepAliveService.stop(this)
        updateUi(false)
        setStatus("未连接", colorSecondary)
        setSettingsExpanded(true)
    }

    private fun savePrefs() {
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putString("ip", ipInput.text.toString().trim())
            .putInt("port", portInput.text.toString().toIntOrNull() ?: TouchClient.DEFAULT_PORT)
            .putFloat("sens", sensitivity)
            .apply()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val token = currentFocus?.windowToken ?: ipInput.windowToken
        imm.hideSoftInputFromWindow(token, 0)
        currentFocus?.clearFocus()
        ipInput.clearFocus()
        portInput.clearFocus()
    }

    override fun onPause() {
        super.onPause()
        savePrefs()
        touchpad.reset()
    }

    override fun onDestroy() {
        if (imeListenerAttached) {
            window.decorView.viewTreeObserver.removeOnGlobalLayoutListener(globalLayoutListener)
            imeListenerAttached = false
        }
        TouchConnection.removeListener(connectionListener)
        handler.removeCallbacksAndMessages(null)
        touchpad.reset()
        super.onDestroy()
    }
}
