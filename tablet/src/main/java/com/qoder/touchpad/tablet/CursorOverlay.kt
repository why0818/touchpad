package com.qoder.touchpad.tablet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * 通过无障碍悬浮窗在屏幕上绘制虚拟鼠标光标。
 * 使用全屏透明容器 + 移动子 View（仅触发局部重绘），
 * 避免每次移动都调用 WindowManager.updateViewLayout 导致的明显延迟。
 * 未连接手机时不显示；按下拖拽、横向/纵向滚动时显示不同样式。
 */
class CursorOverlay(context: Context) {

    enum class Mode { NORMAL, PRESSED, PRESSED_RIGHT, SCROLL_H, SCROLL_V }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    private val sizePx = (36f * density).toInt().coerceAtLeast(24)
    private val root = FrameLayout(context)
    private val view = CursorView(context)
    private var added = false
    private var mode = Mode.NORMAL

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    init {
        root.addView(
            view,
            FrameLayout.LayoutParams(sizePx, sizePx).apply {
                gravity = Gravity.TOP or Gravity.START
            }
        )
    }

    val isVisible: Boolean
        get() = added && root.isAttachedToWindow

    val isAttached: Boolean
        get() = added && root.isAttachedToWindow

    fun show(x: Float, y: Float) {
        if (added && !root.isAttachedToWindow) {
            try {
                wm.removeView(root)
            } catch (_: Exception) {
            }
            added = false
        }
        if (!added) {
            try {
                wm.addView(root, params)
                added = true
            } catch (_: Exception) {
                added = false
                return
            }
        }
        moveTo(x, y)
    }

    fun moveTo(x: Float, y: Float) {
        if (!added) return
        view.translationX = x - sizePx / 2f
        view.translationY = y - sizePx / 2f
    }

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        view.mode = newMode
        if (added) view.invalidate()
    }

    fun hide() {
        if (!added) return
        try {
            wm.removeView(root)
        } catch (_: Exception) {
        }
        added = false
    }

    private class CursorView(context: Context) : View(context) {
        private val d = resources.displayMetrics.density
        var mode: Mode = Mode.NORMAL

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x14FFFFFF
            style = Paint.Style.FILL
        }
        private val pressedFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x335B9BFF
            style = Paint.Style.FILL
        }
        private val scrollFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x1F4C8DFF
            style = Paint.Style.FILL
        }
        private val darkStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 4f * d
        }
        private val lightStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2f * d
        }
        private val accentStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF5B9BFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * d
        }
        private val dotShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99000000.toInt()
            style = Paint.Style.FILL
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            style = Paint.Style.FILL
        }
        private val accentFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF5B9BFF.toInt()
            style = Paint.Style.FILL
        }
        private val rightFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x3322D3EE
            style = Paint.Style.FILL
        }
        private val rightStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF22D3EE.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * d
        }
        private val rightDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF22D3EE.toInt()
            style = Paint.Style.FILL
        }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF5B9BFF.toInt()
            style = Paint.Style.FILL
        }
        private val arrowPath = Path()

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = 11f * d
            when (mode) {
                Mode.PRESSED -> {
                    canvas.drawCircle(cx, cy, r, pressedFill)
                    canvas.drawCircle(cx, cy, r, darkStroke)
                    canvas.drawCircle(cx, cy, r, accentStroke)
                    canvas.drawCircle(cx, cy, 4.6f * d, dotShadow)
                    canvas.drawCircle(cx, cy, 4.2f * d, accentFill)
                    canvas.drawCircle(cx, cy, 1.7f * d, dot)
                }
                Mode.PRESSED_RIGHT -> {
                    canvas.drawCircle(cx, cy, r, rightFill)
                    canvas.drawCircle(cx, cy, r, darkStroke)
                    canvas.drawCircle(cx, cy, r, rightStroke)
                    canvas.drawCircle(cx, cy, 4.6f * d, dotShadow)
                    canvas.drawCircle(cx, cy, 4.2f * d, rightDot)
                    canvas.drawCircle(cx, cy, 1.7f * d, dot)
                }
                Mode.SCROLL_H, Mode.SCROLL_V -> {
                    canvas.drawCircle(cx, cy, r, scrollFill)
                    canvas.drawCircle(cx, cy, r, darkStroke)
                    canvas.drawCircle(cx, cy, r, lightStroke)
                    if (mode == Mode.SCROLL_H) {
                        drawArrow(canvas, cx - 5.8f * d, cy, -1f, 0f)
                        drawArrow(canvas, cx + 5.8f * d, cy, 1f, 0f)
                    } else {
                        drawArrow(canvas, cx, cy - 5.8f * d, 0f, -1f)
                        drawArrow(canvas, cx, cy + 5.8f * d, 0f, 1f)
                    }
                }
                Mode.NORMAL -> {
                    canvas.drawCircle(cx, cy, r, fill)
                    canvas.drawCircle(cx, cy, r, darkStroke)
                    canvas.drawCircle(cx, cy, r, lightStroke)
                    canvas.drawCircle(cx, cy, 3.6f * d, dotShadow)
                    canvas.drawCircle(cx, cy, 2.2f * d, dot)
                }
            }
        }

        private fun drawArrow(canvas: Canvas, x: Float, y: Float, dx: Float, dy: Float) {
            val tipLen = 3.2f * d
            val baseBack = 2.0f * d
            val halfWidth = 2.9f * d
            // 垂直于方向的向量
            val px = -dy
            val py = dx
            arrowPath.reset()
            arrowPath.moveTo(x + dx * tipLen, y + dy * tipLen)
            arrowPath.lineTo(
                x - dx * baseBack + px * halfWidth,
                y - dy * baseBack + py * halfWidth
            )
            arrowPath.lineTo(
                x - dx * baseBack - px * halfWidth,
                y - dy * baseBack - py * halfWidth
            )
            arrowPath.close()
            canvas.drawPath(arrowPath, arrowPaint)
        }
    }
}
