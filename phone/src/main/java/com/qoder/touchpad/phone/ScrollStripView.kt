package com.qoder.touchpad.phone

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/**
 * 竖屏单手操作时位于触摸板左右边缘的纵向滚动条。
 * 实际触摸区域比视觉更宽，手指在条内上下滑动即可向平板发送滚动指令，不移动光标。
 * 3 秒无操作后向屏幕侧边收起隐藏。
 */
class ScrollStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onScrollBy(dyDp: Float)
    }

    var listener: Listener? = null
    var alignLeft: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private var active = false
    private var lastY = 0f
    private var targetCenterY = -1f
    private var smoothCenterY = -1f
    private var handleAnimating = false
    private var visualFraction = 1f
    private var visualAnimator: ValueAnimator? = null

    private fun themeColor(attrRes: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!context.theme.resolveAttribute(attrRes, tv, true)) return fallback
        return if (tv.resourceId != 0) context.getColor(tv.resourceId) else tv.data
    }

    private val accent = themeColor(R.attr.cAccent, 0xFF4C8DFF.toInt())
    private val trackColor = themeColor(R.attr.cPillStroke, 0xFF243B55.toInt())

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = trackColor and 0x00FFFFFF
        style = Paint.Style.FILL
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val margin = 12f * density
    private val handleHeight = 48f * density
    private val trackWidth = 4f * density
    private val handleWidth = 9f * density
    private val edgeGap = 3f * density

    private val hideRunnable = Runnable {
        if (!active) animateVisual(0f)
    }

    private val handleAnimator = object : Runnable {
        override fun run() {
            if (targetCenterY < 0f) {
                handleAnimating = false
                return
            }
            if (smoothCenterY < 0f) smoothCenterY = targetCenterY
            val diff = targetCenterY - smoothCenterY
            if (abs(diff) < 0.5f) {
                smoothCenterY = targetCenterY
                handleAnimating = false
                invalidate()
                return
            }
            smoothCenterY += diff * 0.35f
            invalidate()
            postOnAnimation(this)
        }
    }

    init {
        isClickable = true
        postDelayed(hideRunnable, HIDE_DELAY_MS)
    }

    private fun clampHandle(y: Float): Float {
        val top = margin + handleHeight / 2f
        val bottom = height - margin - handleHeight / 2f
        if (bottom <= top) return height / 2f
        return y.coerceIn(top, bottom)
    }

    private fun startHandleAnimation() {
        if (handleAnimating) return
        handleAnimating = true
        postOnAnimation(handleAnimator)
    }

    private fun scheduleHide() {
        removeCallbacks(hideRunnable)
        postDelayed(hideRunnable, HIDE_DELAY_MS)
    }

    private fun animateVisual(target: Float) {
        visualAnimator?.cancel()
        visualAnimator = ValueAnimator.ofFloat(visualFraction, target).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                visualFraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun wake() {
        animateVisual(1f)
        scheduleHide()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(hideRunnable)
        visualAnimator?.cancel()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                active = true
                lastY = event.y
                if (smoothCenterY < 0f) smoothCenterY = height / 2f
                targetCenterY = clampHandle(event.y)
                startHandleAnimation()
                wake()
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (active) {
                    val dy = event.y - lastY
                    lastY = event.y
                    targetCenterY = clampHandle(event.y)
                    startHandleAnimation()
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
                    if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    scheduleHide()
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
        if (visualFraction <= 0.01f || height <= 0) return
        val top = margin
        val bottom = height - margin
        if (bottom <= top) return

        val baseCx = if (alignLeft) {
            edgeGap + handleWidth / 2f
        } else {
            width - edgeGap - handleWidth / 2f
        }
        val cx = if (alignLeft) {
            baseCx * visualFraction
        } else {
            width - (width - baseCx) * visualFraction
        }

        trackPaint.alpha = (0x55 * visualFraction).toInt()
        rect.set(
            cx - trackWidth / 2f,
            top,
            cx + trackWidth / 2f,
            bottom
        )
        canvas.drawRoundRect(rect, trackWidth / 2f, trackWidth / 2f, trackPaint)

        val half = handleHeight / 2f
        val cy = if (smoothCenterY < 0f) height / 2f else smoothCenterY
        val handleTop = (cy - half).coerceAtLeast(top)
        val handleBottom = (cy + half).coerceAtMost(bottom)
        handlePaint.alpha = ((if (active) 0xFF else 0xCC) * visualFraction).toInt()
        rect.set(
            cx - handleWidth / 2f,
            handleTop,
            cx + handleWidth / 2f,
            handleBottom
        )
        canvas.drawRoundRect(rect, handleWidth / 2f, handleWidth / 2f, handlePaint)
    }

    companion object {
        private const val HIDE_DELAY_MS = 3000L
    }
}
