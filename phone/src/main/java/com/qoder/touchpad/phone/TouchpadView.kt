package com.qoder.touchpad.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 触摸板手势采集视图。
 * 距离统一以 dp 为单位上报，由平板端按自身屏幕密度换算为像素。
 */
class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onMove(dx: Float, dy: Float)
        fun onTap()
        fun onRightTap()
        fun onScroll(dx: Float, dy: Float)
        fun onDragDown()
        fun onDragUp()
        fun onMultiFingerGesture(fingers: Int, direction: String)
        fun onPinch(zoomIn: Boolean)
    }

    var listener: Listener? = null

    private enum class Mode { IDLE, UNDECIDED, MOVE, SCROLL, PINCH, DRAG, GESTURE, GESTURE_DONE, IGNORE }

    private var mode = Mode.IDLE
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastAvgY = 0f
    private var lastAvgX = 0f
    private var scrollAccum = 0f
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f
    private var maxPointers = 0
    private var multiTouchSeen = false
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gesturePointers = 0
    private var pinchStartSpan = 0f
    private var lastPinchSpan = 0f

    // 指针速度平滑与非线性加速（参考触控板设计：慢速精细、快速加速）
    private var lastMoveTimeMs = 0L
    private var smoothedSpeedDp = 0f

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val density = resources.displayMetrics.density
    // 单指开始移动的阈值：比系统 touchSlop 更小，便于精细操控
    private val moveSlop = (4f * density).coerceAtMost(touchSlop).coerceAtLeast(2f * density)
    // 长按拖动触发时间：需要明显按住不动后才会进入拖拽，避免精细移动误触
    private val longPressTimeout = 600L

    private val longPressRunnable = Runnable {
        if (mode == Mode.UNDECIDED && !multiTouchSeen) {
            mode = Mode.DRAG
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            listener?.onDragDown()
            invalidate()
        }
    }

    private fun themeColor(attrRes: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!context.theme.resolveAttribute(attrRes, tv, true)) return fallback
        return if (tv.resourceId != 0) context.getColor(tv.resourceId) else tv.data
    }

    private val touchPoints = ArrayList<Pair<Float, Float>>()
    private val touchGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themeColor(R.attr.cTouchGlow, 0x334C8DFF)
        style = Paint.Style.FILL
    }
    private val touchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themeColor(R.attr.cTouchCore, 0x66FFFFFF)
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themeColor(R.attr.cPadDot, 0x14FFFFFF)
        style = Paint.Style.FILL
    }
    private val feedbackRadius = 26f * density
    private val touchCoreRadius = 9f * density
    private val dotRadius = 1.1f * density
    private val dotSpacing = 26f * density
    private val dotInset = 18f * density

    init {
        isClickable = true
        isFocusable = true
    }

    /** 断开连接或复位时调用，确保结束进行中的拖拽。 */
    fun reset() {
        removeCallbacks(longPressRunnable)
        if (mode == Mode.DRAG) listener?.onDragUp()
        mode = Mode.IDLE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        multiTouchSeen = false
        scrollAccum = 0f
        scrollAccumX = 0f
        scrollAccumY = 0f
        pinchStartSpan = 0f
        lastPinchSpan = 0f
        resetPointerFilter()
        touchPoints.clear()
        invalidate()
    }

    private fun avgY(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) sum += event.getY(i)
        return sum / event.pointerCount
    }

    private fun avgX(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) sum += event.getX(i)
        return sum / event.pointerCount
    }

    private fun twoFingerSpan(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }

    private fun resetPointerFilter() {
        lastMoveTimeMs = 0L
        smoothedSpeedDp = 0f
    }

    private fun accelerationGain(speedDp: Float): Float {
        val x = maxOf(0f, speedDp - 50f) / 600f
        val factor = 0.65f + 0.90f * (1f - kotlin.math.exp(-x))
        return factor.coerceIn(0.65f, 1.55f)
    }

    private fun emitMove(rawDxPx: Float, rawDyPx: Float, timeMs: Long) {
        val rawDx = rawDxPx / density
        val rawDy = rawDyPx / density
        if (rawDx == 0f && rawDy == 0f) return
        val dtMs = if (lastMoveTimeMs == 0L) {
            16L
        } else {
            (timeMs - lastMoveTimeMs).coerceIn(4L, 48L)
        }
        lastMoveTimeMs = timeMs
        val speed = hypot(rawDx.toDouble(), rawDy.toDouble()).toFloat() * 1000f / dtMs
        smoothedSpeedDp += (speed - smoothedSpeedDp) * 0.28f
        val gain = accelerationGain(smoothedSpeedDp)
        listener?.onMove(rawDx * gain, rawDy * gain)
    }

    private fun updatePoints(event: MotionEvent) {
        touchPoints.clear()
        for (i in 0 until event.pointerCount) {
            touchPoints.add(event.getX(i) to event.getY(i))
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = Mode.UNDECIDED
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                lastX = downX
                lastY = downY
                maxPointers = 1
                multiTouchSeen = false
                scrollAccum = 0f
                scrollAccumX = 0f
                scrollAccumY = 0f
                resetPointerFilter()
                lastMoveTimeMs = event.eventTime
                removeCallbacks(longPressRunnable)
                postDelayed(longPressRunnable, longPressTimeout)
                updatePoints(event)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(longPressRunnable)
                maxPointers = maxOf(maxPointers, event.pointerCount)
                if (event.pointerCount >= 3) {
                    multiTouchSeen = true
                    if (mode != Mode.DRAG && mode != Mode.GESTURE_DONE) {
                        mode = Mode.GESTURE
                        gestureStartX = avgX(event)
                        gestureStartY = avgY(event)
                        gesturePointers = event.pointerCount
                        scrollAccum = 0f
                        scrollAccumX = 0f
                        scrollAccumY = 0f
                    }
                    updatePoints(event)
                    return true
                }
                if (!multiTouchSeen) {
                    multiTouchSeen = true
                    if (mode == Mode.UNDECIDED || mode == Mode.MOVE) {
                        mode = Mode.UNDECIDED
                        lastAvgY = avgY(event)
                        lastAvgX = avgX(event)
                        scrollAccum = 0f
                        scrollAccumX = 0f
                        scrollAccumY = 0f
                        pinchStartSpan = twoFingerSpan(event)
                        lastPinchSpan = pinchStartSpan
                    }
                }
                updatePoints(event)
            }

            MotionEvent.ACTION_MOVE -> {
                updatePoints(event)
                if (mode == Mode.DRAG) {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val x = event.getX(idx)
                        val y = event.getY(idx)
                        val rawDx = x - lastX
                        val rawDy = y - lastY
                        lastX = x
                        lastY = y
                        emitMove(rawDx, rawDy, event.eventTime)
                    }
                    return true
                }

                if (event.pointerCount >= 3) {
                    if (mode != Mode.GESTURE && mode != Mode.GESTURE_DONE && mode != Mode.DRAG) {
                        mode = Mode.GESTURE
                        gestureStartX = avgX(event)
                        gestureStartY = avgY(event)
                        gesturePointers = event.pointerCount
                    }
                    if (mode == Mode.GESTURE) {
                        val dx = avgX(event) - gestureStartX
                        val dy = avgY(event) - gestureStartY
                        val threshold = 36f * density
                        if (hypot(dx.toDouble(), dy.toDouble()) > threshold) {
                            val direction = if (abs(dx) > abs(dy)) {
                                if (dx > 0f) "R" else "L"
                            } else {
                                if (dy < 0f) "U" else "D"
                            }
                            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            listener?.onMultiFingerGesture(gesturePointers, direction)
                            mode = Mode.GESTURE_DONE
                        }
                    }
                    return true
                }
                if (mode == Mode.IGNORE || mode == Mode.GESTURE || mode == Mode.GESTURE_DONE) return true

                if (event.pointerCount >= 2) {
                    val ay = avgY(event)
                    val ax = avgX(event)
                    val span = twoFingerSpan(event)
                    when (mode) {
                        Mode.SCROLL -> {
                            val dy = ay - lastAvgY
                            val dx = ax - lastAvgX
                            lastAvgY = ay
                            lastAvgX = ax
                            if (dx != 0f || dy != 0f) listener?.onScroll(dx / density, dy / density)
                        }
                        Mode.PINCH -> {
                            if (lastPinchSpan > 0f) {
                                val ratio = span / lastPinchSpan
                                if (ratio >= 1.12f) {
                                    lastPinchSpan = span
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    listener?.onPinch(true)
                                } else if (ratio <= 0.89f) {
                                    lastPinchSpan = span
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    listener?.onPinch(false)
                                }
                            } else {
                                lastPinchSpan = span
                            }
                        }
                        Mode.UNDECIDED -> {
                            val spanRatio = if (pinchStartSpan > 0f) span / pinchStartSpan else 1f
                            if (pinchStartSpan > 0f && (spanRatio >= 1.18f || spanRatio <= 0.85f)) {
                                mode = Mode.PINCH
                                lastPinchSpan = span
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                listener?.onPinch(spanRatio > 1f)
                            } else {
                                scrollAccumY += ay - lastAvgY
                                scrollAccumX += ax - lastAvgX
                                lastAvgY = ay
                                lastAvgX = ax
                                val dist = hypot(scrollAccumX.toDouble(), scrollAccumY.toDouble())
                                if (dist > touchSlop) {
                                    mode = Mode.SCROLL
                                    listener?.onScroll(scrollAccumX / density, scrollAccumY / density)
                                    scrollAccumX = 0f
                                    scrollAccumY = 0f
                                }
                            }
                        }
                        else -> {}
                    }
                    return true
                }

                // 单指移动
                if (multiTouchSeen) return true
                val x = event.x
                val y = event.y
                when (mode) {
                    Mode.UNDECIDED -> {
                        val totalDx = x - downX
                        val totalDy = y - downY
                        val dist = hypot(totalDx.toDouble(), totalDy.toDouble())
                        if (dist > moveSlop) {
                            removeCallbacks(longPressRunnable)
                            mode = Mode.MOVE
                            lastX = x
                            lastY = y
                            emitMove(totalDx, totalDy, event.eventTime)
                        } else if (dist > 1.5f * density) {
                            // 手指有轻微移动时重新计时，始终移动就不会误触拖拽
                            removeCallbacks(longPressRunnable)
                            postDelayed(longPressRunnable, longPressTimeout)
                        }
                    }
                    Mode.MOVE -> {
                        val rawDx = x - lastX
                        val rawDy = y - lastY
                        lastX = x
                        lastY = y
                        emitMove(rawDx, rawDy, event.eventTime)
                    }
                    else -> {}
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                when (mode) {
                    Mode.SCROLL -> mode = Mode.IGNORE
                    Mode.PINCH -> mode = Mode.IGNORE
                    Mode.GESTURE -> mode = Mode.IGNORE
                    else -> {}
                }
                // 双指轻点判定依赖 maxPointers，剩余手指的移动会被 multiTouchSeen 屏蔽
                updatePoints(event)
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                when (mode) {
                    Mode.DRAG -> listener?.onDragUp()
                    Mode.UNDECIDED -> {
                        if (maxPointers == 1 && !multiTouchSeen) {
                            listener?.onTap()
                        } else if (maxPointers == 2 && multiTouchSeen) {
                            listener?.onRightTap()
                        }
                    }
                    else -> {}
                }
                mode = Mode.IDLE
                activePointerId = MotionEvent.INVALID_POINTER_ID
                multiTouchSeen = false
                scrollAccum = 0f
                scrollAccumX = 0f
                scrollAccumY = 0f
                pinchStartSpan = 0f
                lastPinchSpan = 0f
                gesturePointers = 0
                resetPointerFilter()
                touchPoints.clear()
                invalidate()
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (mode == Mode.DRAG) listener?.onDragUp()
                mode = Mode.IDLE
                activePointerId = MotionEvent.INVALID_POINTER_ID
                multiTouchSeen = false
                scrollAccum = 0f
                scrollAccumX = 0f
                scrollAccumY = 0f
                pinchStartSpan = 0f
                lastPinchSpan = 0f
                gesturePointers = 0
                resetPointerFilter()
                touchPoints.clear()
                invalidate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 淡淡的点阵，增强触摸板质感
        var y = dotInset
        while (y <= height - dotInset) {
            var x = dotInset
            while (x <= width - dotInset) {
                canvas.drawCircle(x, y, dotRadius, dotPaint)
                x += dotSpacing
            }
            y += dotSpacing
        }
        for ((x, y) in touchPoints) {
            canvas.drawCircle(x, y, feedbackRadius, touchGlowPaint)
            canvas.drawCircle(x, y, touchCoreRadius, touchPaint)
        }
    }
}
