package com.qoder.touchpad.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View

/**
 * 竖屏单手操作时位于触摸板右侧边缘的纵向滚动条。
 * 手指在条内上下滑动即可向平板发送滚动指令，不移动光标。
 */
class ScrollStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onScrollBy(dyDp: Float)
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private var active = false
    private var lastY = 0f
    private var handleCenterY = -1f

    private fun themeColor(attrRes: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!context.theme.resolveAttribute(attrRes, tv, true)) return fallback
        return if (tv.resourceId != 0) context.getColor(tv.resourceId) else tv.data
    }

    private val accent = themeColor(R.attr.cAccent, 0xFF4C8DFF.toInt())
    private val trackColor = themeColor(R.attr.cPillStroke, 0xFF243B55.toInt())

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (trackColor and 0x00FFFFFF) or 0x55000000
        style = Paint.Style.FILL
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val margin = 10f * density
    private val handleHeight = 56f * density
    private val trackWidth = 10f * density
    private val handleWidth = 16f * density

    private fun clampHandle(y: Float): Float {
        val top = margin + handleHeight / 2f
        val bottom = height - margin - handleHeight / 2f
        if (bottom <= top) return height / 2f
        return y.coerceIn(top, bottom)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                active = true
                lastY = event.y
                handleCenterY = clampHandle(event.y)
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (active) {
                    val dy = event.y - lastY
                    lastY = event.y
                    handleCenterY = clampHandle(event.y)
                    if (dy != 0f) {
                        listener?.onScrollBy(dy / density)
                    }
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (active) {
                    active = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width - handleWidth / 2f - 3f * density
        val top = margin
        val bottom = height - margin
        if (bottom <= top) return

        rect.set(
            cx - trackWidth / 2f,
            top,
            cx + trackWidth / 2f,
            bottom
        )
        canvas.drawRoundRect(rect, trackWidth / 2f, trackWidth / 2f, trackPaint)

        val half = handleHeight / 2f
        val cy = if (handleCenterY < 0f) height / 2f else clampHandle(handleCenterY)
        val handleTop = (cy - half).coerceAtLeast(top)
        val handleBottom = (cy + half).coerceAtMost(bottom)
        rect.set(
            cx - handleWidth / 2f,
            handleTop,
            cx + handleWidth / 2f,
            handleBottom
        )
        handlePaint.alpha = if (active) 0xFF else 0xAA
        canvas.drawRoundRect(rect, handleWidth / 2f, handleWidth / 2f, handlePaint)
    }
}
