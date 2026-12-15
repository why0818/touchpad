package com.qoder.touchpad.tablet

import android.inputmethodservice.InputMethodService
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 轻量输入法：把手机端传来的文字通过 InputConnection 写入当前聚焦的输入框。
 * 用于向日葵、ToDesk 等只接受输入法/按键事件的远程控制类应用。
 */
class TouchpadImeService : InputMethodService() {

    companion object {
        @Volatile
        var instance: TouchpadImeService? = null
            private set
    }

    private var lastMirroredText: String? = null

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        AppLog.i("IME", "触摸板键盘服务创建")
        instance = this
    }

    override fun onDestroy() {
        AppLog.i("IME", "触摸板键盘服务销毁")
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        lastMirroredText = null
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    fun hasInputConnection(): Boolean = currentInputConnection != null

    /** 用完整文本替换本输入法上一次写入的内容 */
    fun applyMirroredText(text: String) {
        val ic = currentInputConnection ?: return
        val prev = lastMirroredText
        if (!prev.isNullOrEmpty()) {
            ic.deleteSurroundingText(prev.length, 0)
        }
        if (text.isNotEmpty()) {
            ic.commitText(text, 1)
        }
        lastMirroredText = text
    }

    fun sendEnter() {
        val ic = currentInputConnection ?: return
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        lastMirroredText = ""
    }

    override fun onCreateInputView(): View {
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF161D25.toInt())
            setPadding((16f * d).toInt(), (10f * d).toInt(), (16f * d).toInt(), (10f * d).toInt())
        }
        val label = TextView(this).apply {
            text = "触摸板键盘（手机端输入的文字会写入这里）；正常打字请切换键盘"
            setTextColor(0xFF93A1B0.toInt())
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val switchBtn = Button(this).apply {
            text = "切换键盘"
            textSize = 13f
            isAllCaps = false
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundResource(R.drawable.btn_secondary)
            setOnClickListener {
                try {
                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
                } catch (_: Exception) {
                }
            }
        }
        root.addView(label)
        root.addView(switchBtn)
        return root
    }
}
