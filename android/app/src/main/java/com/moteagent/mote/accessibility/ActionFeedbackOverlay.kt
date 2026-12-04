package com.moteagent.mote.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.min

/**
 * Transient, non-touchable visual feedback while Dot operates the screen:
 * a soft amber edge glow plus a fading light mark for each tap/swipe.
 *
 * It is deliberately a separate overlay from the floating bubble so it can
 * never intercept a touch and can be removed independently.
 */
class ActionFeedbackOverlay(private val service: AccessibilityService) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var feedbackView: FeedbackView? = null
    private var params: WindowManager.LayoutParams? = null
    private var activeActions = 0

    @Synchronized
    fun beginAction() {
        activeActions += 1
        mainHandler.post {
            ensureView()
            feedbackView?.setGlow(true)
        }
    }

    @Synchronized
    fun endAction() {
        activeActions = (activeActions - 1).coerceAtLeast(0)
        if (activeActions == 0) {
            mainHandler.postDelayed(
                {
                    if (activeActions == 0) feedbackView?.setGlow(false)
                },
                900,
            )
        }
    }

    fun showTap(x: Int, y: Int) {
        mainHandler.post {
            ensureView()
            feedbackView?.addTap(x.toFloat(), y.toFloat())
        }
    }

    fun showSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int) {
        mainHandler.post {
            ensureView()
            feedbackView?.addSwipe(
                startX.toFloat(),
                startY.toFloat(),
                endX.toFloat(),
                endY.toFloat(),
                durationMs.coerceIn(120, 1_200),
            )
        }
    }

    fun destroy() {
        mainHandler.post {
            feedbackView?.let { view ->
                if (view.isAttachedToWindow) {
                    runCatching { windowManager.removeView(view) }
                }
            }
            feedbackView = null
            params = null
        }
    }

    private fun ensureView() {
        if (feedbackView != null) return
        val view = FeedbackView(service)
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        runCatching {
            windowManager.addView(view, layout)
            feedbackView = view
            params = layout
        }
    }

    private class FeedbackView(context: android.content.Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 26f * density
            color = Color.argb(100, 255, 214, 107)
            maskFilter = BlurMaskFilter(20f * density, BlurMaskFilter.Blur.NORMAL)
        }
        private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            color = Color.argb(155, 255, 221, 130)
        }
        private val tapPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val swipePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val taps = ArrayList<TapMark>()
        private val swipes = ArrayList<SwipeMark>()
        private var glowVisible = false
        private var glowAmount = 0f

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            isClickable = false
            isFocusable = false
        }

        fun setGlow(visible: Boolean) {
            glowVisible = visible
            invalidate()
            if (visible) postInvalidateOnAnimation() else invalidate()
        }

        fun addTap(x: Float, y: Float) {
            taps.add(TapMark(x, y, SystemClock.uptimeMillis()))
            invalidate()
        }

        fun addSwipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Int) {
            swipes.add(
                SwipeMark(
                    startX,
                    startY,
                    endX,
                    endY,
                    SystemClock.uptimeMillis(),
                    durationMs.toLong(),
                ),
            )
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = SystemClock.uptimeMillis()
            val target = if (glowVisible) 1f else 0f
            glowAmount += (target - glowAmount) * 0.18f
            if (glowAmount < 0.01f) glowAmount = target

            if (glowAmount > 0.01f) {
                glowPaint.alpha = (100 * glowAmount).toInt()
                innerGlowPaint.alpha = (155 * glowAmount).toInt()
                // Cover the real screen edge, including status/navigation areas.
                val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
                val radius = 26f * density
                canvas.drawRoundRect(rect, radius, radius, glowPaint)
                canvas.drawRoundRect(rect, radius, radius, innerGlowPaint)
            }

            taps.removeAll { now - it.startedAt > TAP_LIFETIME_MS }
            for (tap in taps) {
                val progress = ((now - tap.startedAt).toFloat() / TAP_LIFETIME_MS).coerceIn(0f, 1f)
                val radius = (12f + 26f * progress) * density
                val alpha = ((1f - progress) * 210).toInt()
                tapPaint.shader = RadialGradient(
                    tap.x,
                    tap.y,
                    radius,
                    intArrayOf(
                        Color.argb(alpha, 255, 250, 218),
                        Color.argb((alpha * 0.65f).toInt(), 255, 210, 90),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(tap.x, tap.y, radius, tapPaint)
                tapPaint.shader = null
                tapPaint.color = Color.argb((alpha * 0.9f).toInt(), 255, 244, 185)
                canvas.drawCircle(tap.x, tap.y, 4.5f * density, tapPaint)
                tapPaint.style = Paint.Style.STROKE
                tapPaint.strokeWidth = 1.5f * density
                tapPaint.color = Color.argb((alpha * 0.8f).toInt(), 255, 229, 145)
                canvas.drawCircle(tap.x, tap.y, radius * 0.55f, tapPaint)
                tapPaint.style = Paint.Style.FILL
            }

            swipes.removeAll { now - it.startedAt > it.durationMs + SWIPE_FADE_MS }
            for (swipe in swipes) {
                val elapsed = now - swipe.startedAt
                val travel = (elapsed.toFloat() / swipe.durationMs).coerceIn(0f, 1f)
                val fade = if (elapsed <= swipe.durationMs) {
                    1f
                } else {
                    (1f - (elapsed - swipe.durationMs) / SWIPE_FADE_MS).coerceIn(0f, 1f)
                }
                val endX = swipe.startX + (swipe.endX - swipe.startX) * travel
                val endY = swipe.startY + (swipe.endY - swipe.startY) * travel
                swipePaint.color = Color.argb((130 * fade).toInt(), 255, 214, 107)
                canvas.drawLine(swipe.startX, swipe.startY, endX, endY, swipePaint)
                val dotRadius = 11f * density
                dotPaint.shader = RadialGradient(
                    endX,
                    endY,
                    dotRadius,
                    intArrayOf(
                        Color.argb((220 * fade).toInt(), 255, 248, 205),
                        Color.argb((95 * fade).toInt(), 255, 205, 80),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(endX, endY, dotRadius, dotPaint)
                dotPaint.shader = null
                dotPaint.color = Color.argb((210 * fade).toInt(), 255, 246, 190)
                canvas.drawCircle(endX, endY, 4f * density, dotPaint)
            }

            if (glowVisible || taps.isNotEmpty() || swipes.isNotEmpty()) {
                postInvalidateOnAnimation()
            } else if (glowAmount > 0.01f) {
                postInvalidateOnAnimation()
            }
        }

        private data class TapMark(val x: Float, val y: Float, val startedAt: Long)

        private data class SwipeMark(
            val startX: Float,
            val startY: Float,
            val endX: Float,
            val endY: Float,
            val startedAt: Long,
            val durationMs: Long,
        )

        private companion object {
            const val TAP_LIFETIME_MS = 720L
            const val SWIPE_FADE_MS = 320L
        }
    }
}
