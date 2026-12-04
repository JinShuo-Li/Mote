package com.moteagent.mote.overlay

import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.moteagent.mote.MoteRuntime
import com.moteagent.mote.markdown.MarkdownTextView
import com.moteagent.mote.network.LinkState
import com.moteagent.mote.state.ApprovalPhase
import com.moteagent.mote.state.ApprovalPolicy
import com.moteagent.mote.state.ApprovalUiState
import com.moteagent.mote.state.ChatMessage
import com.moteagent.mote.state.DotVisualState
import com.moteagent.mote.voice.VoiceInputActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

class MoteOverlayManager(
    private val service: Service,
    private val runtime: MoteRuntime,
) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var panelScope: CoroutineScope? = null
    private var dotView: DotShapeView? = null
    private var dotParams: WindowManager.LayoutParams? = null
    private var dotAnimator: ObjectAnimator? = null
    private var snapAnimator: ValueAnimator? = null
    private var colorAnimator: ValueAnimator? = null
    private var pulseAnimator: AnimatorSet? = null
    private var stateJob: Job? = null
    private var panelView: LinearLayout? = null
    private var approvalCountdownJob: Job? = null
    private var docked = true
    private var dockRight = true
    private var currentDotColor = Color.rgb(56, 102, 101)

    init {
        scope.launch { runtime.state.visualState.collect { updateDotState(it) } }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showDot() {
        if (!Settings.canDrawOverlays(service)) {
            runtime.state.addLog("Cannot show floating orb: overlay permission not granted")
            return
        }
        if (dotView != null) return
        val size = fullSize()
        val view = DotShapeView(service).apply {
            setDotColor(currentDotColor)
            setDockRight(true)
            setMorph(0f)
            contentDescription = "Mote, idle. Drag to reposition, tap to open panel."
        }
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dockedX(size, right = true)
            y = service.resources.displayMetrics.heightPixels / 3
        }
        view.setOnTouchListener(DotTouchListener(view))
        try {
            windowManager.addView(view, params)
            dotView = view
            dotParams = params
            docked = true
            dockRight = true
            updateDotState(runtime.state.visualState.value)
        } catch (error: SecurityException) {
            runtime.state.addLog("Failed to create floating orb: ${error.message ?: "Missing permission"}")
        }
    }

    /** Morphs between a slim vertical edge tab and the full circular Dot. */
    private inner class DotShapeView(context: android.content.Context) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * resources.displayMetrics.density
            color = Color.argb(150, 255, 255, 255)
        }
        private val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(247, 245, 239)
        }
        private var color = currentDotColor
        private var morph = 0f
        private var rightSide = true

        init {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun setDotColor(value: Int) {
            color = value
            fill.color = value
            invalidate()
        }

        fun setMorph(value: Float) {
            morph = value.coerceIn(0f, 1f)
            invalidate()
        }

        fun isExpanded(): Boolean = morph > 0.5f

        fun setDockRight(value: Boolean) {
            rightSide = value
            flushPivot()
            invalidate()
        }

        private fun flushPivot() {
            pivotX = if (rightSide) 0f else width.toFloat()
            pivotY = height / 2f
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            flushPivot()
        }

        override fun onDraw(canvas: Canvas) {
            val tabWidth = 12.dp().toFloat()
            val tabHeight = 54.dp().toFloat()
            val orb = fullSize().toFloat()
            val shapeWidth = tabWidth + (orb - tabWidth) * morph
            val shapeHeight = tabHeight + (orb - tabHeight) * morph
            val left = if (rightSide) 0f else width - shapeWidth
            val rect = RectF(left, (height - shapeHeight) / 2f, left + shapeWidth, 0f)
            rect.bottom = rect.top + shapeHeight
            val radius = shapeWidth / 2f
            canvas.drawRoundRect(rect, radius, radius, fill)
            canvas.drawRoundRect(rect, radius, radius, stroke)
            val dotRadius = (2.8f + 2.6f * morph) * resources.displayMetrics.density
            canvas.drawCircle(rect.centerX(), rect.centerY(), dotRadius, accent)
        }
    }

    private inner class DotTouchListener(private val view: View) : View.OnTouchListener {
        private var initialX = 0
        private var initialY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var moved = false
        private var expandedForDrag = false
        private var velocityTracker: VelocityTracker? = null
        private val touchSlop = ViewConfiguration.get(service).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val params = dotParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    stateJob?.cancel()
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    expandedForDrag = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    var dx = event.rawX - touchX
                    var dy = event.rawY - touchY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        if (docked) {
                            expandForTouch(view)
                            initialX = params.x
                            initialY = params.y
                            touchX = event.rawX
                            touchY = event.rawY
                            expandedForDrag = true
                            dx = 0f
                            dy = 0f
                        }
                    }
                    if (moved) {
                        params.x = initialX + dx.roundToInt()
                        params.y = initialY + dy.roundToInt()
                        constrainToScreen(params, view)
                        windowManager.updateViewLayout(view, params)
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    velocityTracker?.computeCurrentVelocity(1000)
                    val velocityX = velocityTracker?.xVelocity ?: 0f
                    velocityTracker?.recycle()
                    velocityTracker = null
                    if (moved) {
                        if (abs(velocityX) > 700f) dockRight = velocityX > 0
                        snapToEdge(view)
                    } else {
                        openPanelFromDot()
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.recycle()
                    velocityTracker = null
                    snapToEdge(view)
                    return true
                }
            }
            return false
        }
    }

    private fun openPanelFromDot() {
        val view = dotView
        if (view == null) {
            showPanel()
            return
        }
        if (!docked) {
            showPanel()
            return
        }
        stateJob?.cancel()
        scope.launch {
            (view as? DotShapeView)?.setDockRight(dockRight)
            animateWindow(view, 1f, poppedX(view.width), 220)
            docked = false
            delay(80)
            showPanel()
        }
    }

    private fun expandForTouch(view: View) {
        val params = dotParams ?: return
        val size = fullSize()
        (view as? DotShapeView)?.setMorph(1f)
        params.x = if (dockRight) {
            (service.resources.displayMetrics.widthPixels - size - 12.dp()).coerceAtLeast(0)
        } else {
            12.dp()
        }
        docked = false
        windowManager.updateViewLayout(view, params)
    }

    private fun snapToEdge(view: View) {
        val params = dotParams ?: return
        val width = service.resources.displayMetrics.widthPixels
        dockRight = params.x + view.width / 2 >= width / 2
        val targetX = dockedX(view.width, dockRight)
        docked = true
        val shape = view as? DotShapeView
        shape?.setDockRight(dockRight)
        snapAnimator?.cancel()
        val startMorph = shape?.let { if (it.isExpanded()) 1f else 0f } ?: 1f
        val startX = params.x
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animator ->
                if (view.isAttachedToWindow) {
                    val fraction = animator.animatedValue as Float
                    shape?.setMorph(startMorph + (0f - startMorph) * fraction)
                    params.x = (startX + (targetX - startX) * fraction).roundToInt()
                    windowManager.updateViewLayout(view, params)
                }
            }
            start()
        }
    }

    private fun tabWidth(): Int = 12.dp()

    private fun fullSize(): Int = 58.dp()

    private fun dockedX(viewWidth: Int, right: Boolean): Int {
        val width = service.resources.displayMetrics.widthPixels
        return if (right) {
            (width - tabWidth() - 8.dp()).coerceAtLeast(0)
        } else {
            -(viewWidth - tabWidth() - 8.dp()).coerceAtMost(0)
        }
    }

    private fun constrainToScreen(params: WindowManager.LayoutParams, view: View) {
        val metrics = service.resources.displayMetrics
        val margin = 8.dp()
        params.x = params.x.coerceIn(
            margin,
            (metrics.widthPixels - view.width - margin).coerceAtLeast(margin),
        )
        params.y = params.y.coerceIn(0, (metrics.heightPixels - view.height).coerceAtLeast(0))
    }

    private fun updateDotState(state: DotVisualState) {
        val view = dotView ?: return
        if (runtime.state.panelVisible.value) {
            view.visibility = View.GONE
            return
        }
        view.visibility = View.VISIBLE
        view.contentDescription = when (state) {
            DotVisualState.IDLE -> "Mote, idle. Tap to open panel."
            DotVisualState.BUSY -> "Mote, working. Tap to open panel."
            DotVisualState.ATTENTION -> "Mote, unread message. Tap to open panel."
        }
        stateJob?.cancel()
        stateJob = scope.launch {
            when (state) {
                DotVisualState.IDLE -> {
                    if (!docked) dockIn(view)
                    animateColorTo(Color.rgb(56, 102, 101))
                }
                DotVisualState.BUSY -> {
                    if (docked) popOut(view)
                    animateColorTo(Color.rgb(176, 123, 63))
                }
                DotVisualState.ATTENTION -> {
                    if (docked) popOut(view)
                    animateColorTo(Color.rgb(163, 68, 94))
                    pulse(view)
                    delay(6_000)
                    if (runtime.state.visualState.value == DotVisualState.ATTENTION) dockIn(view)
                }
            }
        }
        startAlpha(state)
    }

    private fun startAlpha(state: DotVisualState) {
        val view = dotView ?: return
        dotAnimator?.cancel()
        dotAnimator = ObjectAnimator.ofFloat(
            view,
            View.ALPHA,
            if (state == DotVisualState.IDLE) 0.55f else 0.72f,
            1f,
        ).apply {
            duration = when (state) {
                DotVisualState.IDLE -> 1_400
                DotVisualState.BUSY -> 480
                DotVisualState.ATTENTION -> 320
            }
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            start()
        }
    }

    private suspend fun popOut(view: View) {
        (view as? DotShapeView)?.setDockRight(dockRight)
        animateWindow(view, 1f, poppedX(view.width), 240)
        docked = false
    }

    private fun poppedX(viewWidth: Int): Int = if (dockRight) {
        (service.resources.displayMetrics.widthPixels - viewWidth - 12.dp()).coerceAtLeast(0)
    } else {
        12.dp()
    }

    private suspend fun dockIn(view: View) {
        (view as? DotShapeView)?.setDockRight(dockRight)
        animateWindow(view, 0f, dockedX(view.width, dockRight), 240)
        docked = true
    }

    private suspend fun animateWindow(
        view: View,
        targetMorph: Float,
        targetX: Int,
        duration: Long,
    ) {
        val params = dotParams ?: return
        val shape = view as? DotShapeView
        suspendCancellableCoroutine { continuation ->
            snapAnimator?.cancel()
            val startMorph = shape?.let { if (it.isExpanded()) 1f else 0f } ?: targetMorph
            val startX = params.x
            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                this.duration = duration
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { value ->
                    if (view.isAttachedToWindow) {
                        val fraction = value.animatedValue as Float
                        shape?.setMorph(startMorph + (targetMorph - startMorph) * fraction)
                        params.x = (startX + (targetX - startX) * fraction).roundToInt()
                        windowManager.updateViewLayout(view, params)
                    }
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    },
                )
            }
            snapAnimator = animator
            continuation.invokeOnCancellation { animator.cancel() }
            animator.start()
        }
    }

    private suspend fun animateColorTo(target: Int) {
        if (currentDotColor == target) return
        suspendCancellableCoroutine { continuation ->
            colorAnimator?.cancel()
            val animator = ValueAnimator.ofObject(ArgbEvaluator(), currentDotColor, target).apply {
                duration = 180
                addUpdateListener { value ->
                    val color = value.animatedValue as Int
                    currentDotColor = color
                    dotView?.setDotColor(color)
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            currentDotColor = target
                            dotView?.setDotColor(target)
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    },
                )
            }
            colorAnimator = animator
            continuation.invokeOnCancellation { animator.cancel() }
            animator.start()
        }
    }

    private fun pulse(view: View) {
        pulseAnimator?.cancel()
        val base = view.scaleX.coerceAtLeast(0.01f)
        val scaleX = ObjectAnimator.ofFloat(view, View.SCALE_X, base, base * 1.12f, base)
        val scaleY = ObjectAnimator.ofFloat(view, View.SCALE_Y, base, base * 1.12f, base)
        pulseAnimator = AnimatorSet().apply {
            playTogether(scaleX, scaleY)
            duration = 260
            start()
        }
    }

    @Suppress("DEPRECATION")
    fun showPanel() {
        if (!Settings.canDrawOverlays(service)) return
        if (panelView != null) return
        stateJob?.cancel()
        runtime.state.setPanelVisible(true)
        dotView?.visibility = View.GONE
        val context = service
        val cream = Color.rgb(255, 253, 248)
        val ink = Color.rgb(32, 40, 38)
        val muted = Color.rgb(92, 99, 95)
        val teal = Color.rgb(47, 111, 106)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.dp(), 10.dp(), 20.dp(), 16.dp())
            background = roundedBackground(cream, 28, Color.rgb(224, 220, 210), 1)
            elevation = 18.dp().toFloat()
        }
        root.addView(
            View(context).apply { background = roundedBackground(Color.rgb(216, 213, 204), 2) },
            LinearLayout.LayoutParams(38.dp(), 4.dp()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = 10.dp()
            },
        )
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "Dot"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink)
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(
            panelButton("Close", primary = false).apply {
                setOnClickListener { hidePanel() }
                setPadding(14.dp(), 8.dp(), 14.dp(), 8.dp())
            },
        )
        root.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 14.dp() },
        )

        // Approvals are hosted inside the panel too: the full-screen overlay is
        // the primary surface, but if it cannot appear the user can still open
        // the dot and approve here instead of losing the turn.
        val approvalHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        root.addView(
            approvalHost,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val messageList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8.dp(), 0, 8.dp())
        }
        val scroll = ScrollView(context).apply {
            addView(messageList)
            isFillViewport = true
        }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val input = EditText(context).apply {
            hint = "Tell Mote what you need…"
            textSize = 15f
            minLines = 2
            maxLines = 4
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(14.dp(), 12.dp(), 14.dp(), 12.dp())
            background = roundedBackground(Color.rgb(247, 245, 239), 18, Color.rgb(216, 213, 204), 1)
            setRawInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
            )
            setText(runtime.state.voiceDraft.value)
            setSelection(text.length)
        }
        root.addView(
            input,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 10.dp() },
        )

        val send = panelButton("Send", primary = true)
        val voice = panelButton("Voice", primary = false)
        val stop = panelButton("Stop", primary = false)
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(send, weightedButtonParams())
            addView(voice, weightedButtonParams())
            addView(stop, weightedButtonParams())
        }
        root.addView(buttons)
        root.addView(
            TextView(context).apply {
                text = if (runtime.settings.screenContextEnabled) {
                    "Screen context enabled · Tap Stop anytime to interrupt"
                } else {
                    "Screen context disabled · UI actions are safely ignored"
                }
                textSize = 11f
                setTextColor(muted)
                setPadding(2.dp(), 10.dp(), 0, 0)
            },
        )

        send.setOnClickListener {
            try {
                if (runtime.sendMessage(input.text.toString())) {
                    input.text.clear()
                } else {
                    Toast.makeText(context, "Not connected to backend", Toast.LENGTH_SHORT).show()
                }
            } catch (error: IllegalArgumentException) {
                Toast.makeText(context, error.message, Toast.LENGTH_SHORT).show()
            }
        }
        voice.setOnClickListener {
            hidePanel()
            context.startActivity(
                Intent(context, VoiceInputActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        stop.setOnClickListener { runtime.cancelActiveTask() }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (service.resources.displayMetrics.heightPixels * 0.68f).roundToInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        try {
            windowManager.addView(root, params)
            panelView = root
            root.translationY = params.height.toFloat()
            root.alpha = 0f
            root.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(280)
                .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                .start()
        } catch (error: SecurityException) {
            runtime.state.addLog("Failed to create quick panel: ${error.message ?: "Missing permission"}")
            return
        }

        val currentScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        panelScope = currentScope
        currentScope.launch {
            runtime.state.messages.collect { messages ->
                renderMessages(messageList, scroll, messages)
            }
        }
        currentScope.launch {
            runtime.state.approval.collect { state ->
                renderApproval(approvalHost, state)
            }
        }
        currentScope.launch {
            combine(runtime.client.status, runtime.state.agentStatus) { link, agent ->
                Triple(link, agent.state, agent.detail)
            }.collect { (link, agentState, _) ->
                val connected = link.state == LinkState.READY || link.state == LinkState.CONNECTED
                send.isEnabled = connected
                voice.isEnabled = connected
                stop.isEnabled = agentState != "idle"
            }
        }
        currentScope.launch {
            runtime.state.voiceDraft.collect { draft ->
                if (draft.isNotEmpty() && input.text.toString() != draft) {
                    input.setText(draft)
                    input.setSelection(draft.length)
                }
            }
        }
    }

    private fun renderApproval(host: LinearLayout, state: ApprovalUiState?) {
        approvalCountdownJob?.cancel()
        approvalCountdownJob = null
        host.removeAllViews()
        if (state == null || state.phase != ApprovalPhase.ACTIVE) {
            host.visibility = View.GONE
            return
        }
        val request = state.request
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(), 12.dp(), 14.dp(), 12.dp())
            background = roundedBackground(
                Color.rgb(255, 241, 243),
                18,
                Color.rgb(196, 92, 112),
                1,
            )
        }
        card.addView(TextView(service).apply {
            text = "High-Risk Approval"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(163, 68, 94))
        })
        card.addView(TextView(service).apply {
            text = request.title
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(36, 51, 49))
            setPadding(0, 4.dp(), 0, 4.dp())
        })
        card.addView(TextView(service).apply {
            text = buildString {
                append(request.reason)
                append("\n")
                append(ApprovalPolicy.describeAction(request.action))
                if (!request.summary.isNullOrBlank()) {
                    append("\n")
                    append(request.summary)
                }
            }
            textSize = 12f
            setTextColor(Color.rgb(74, 63, 66))
        })
        val countdown = TextView(service).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(163, 68, 94))
            setPadding(0, 8.dp(), 0, 4.dp())
        }
        card.addView(countdown)
        val deny = panelButton("Deny", primary = false)
        val approve = panelButton("Approve", primary = true)
        val buttons = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(deny, weightedButtonParams())
            addView(approve, weightedButtonParams())
        }
        card.addView(buttons)
        approve.setOnClickListener {
            if (!runtime.respondToApproval(approved = true)) {
                Toast.makeText(service, "Approval expired", Toast.LENGTH_SHORT).show()
            }
        }
        deny.setOnClickListener {
            if (!runtime.respondToApproval(approved = false)) {
                Toast.makeText(service, "Approval expired", Toast.LENGTH_SHORT).show()
            }
        }
        host.addView(
            card,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 8.dp() },
        )
        host.visibility = View.VISIBLE
        approvalCountdownJob = scope.launch {
            while (true) {
                val remaining = ApprovalPolicy.remainingSeconds(state.expiresAt)
                if (remaining <= 0) {
                    runtime.expireApproval(request.requestId, request.turnId)
                    break
                }
                countdown.text = "${remaining}s remaining · Auto-denies on expiry"
                delay(250)
            }
        }
    }

    private fun renderMessages(container: LinearLayout, scroll: ScrollView, messages: List<ChatMessage>) {
        container.removeAllViews()
        if (messages.isEmpty()) {
            container.addView(TextView(service).apply {
                text = "No messages yet. Try sending a safe instruction."
                setTextColor(Color.rgb(90, 99, 94))
            })
            return
        }
        var lastBlock: View? = null
        val userBubble = Color.rgb(220, 235, 231)
        val dotBubble = Color.rgb(247, 245, 239)
        messages.takeLast(30).forEach { message ->
            val fromUser = message.fromUser
            val block = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14.dp(), 11.dp(), 14.dp(), 12.dp())
                background = roundedBackground(
                    if (fromUser) userBubble else dotBubble,
                    18,
                    if (fromUser) null else Color.rgb(232, 228, 219),
                    1,
                )
            }
            block.addView(TextView(service).apply {
                text = if (fromUser) "You" else "Mote"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(47, 111, 106))
            })
            block.addView(MarkdownTextView(service).apply {
                if (fromUser) {
                    text = message.text
                    setTextColor(Color.rgb(23, 63, 59))
                } else {
                    setMarkdown(message.text)
                }
                setPadding(0, 3.dp(), 0, 0)
            })
            if (message.detail.isNotBlank()) {
                block.addView(TextView(service).apply {
                    text = message.detail
                    textSize = 10f
                    setTextColor(Color.rgb(110, 116, 111))
                    setPadding(0, 4.dp(), 0, 0)
                })
            }
            container.addView(
                block,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = 4.dp()
                    bottomMargin = 4.dp()
                },
            )
            lastBlock = block
        }
        // Show the beginning of the latest reply rather than its bottom: long
        // Markdown answers should start with the heading, not the tail.
        scroll.post {
            val target = lastBlock ?: return@post
            scroll.scrollTo(0, target.top)
        }
    }

    private fun roundedBackground(
        color: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp.dp().toFloat()
        if (strokeColor != null) setStroke(strokeWidthDp.dp(), strokeColor)
    }

    private fun panelButton(label: String, primary: Boolean = false): Button = Button(service).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        minHeight = 0
        minimumHeight = 42.dp()
        setPadding(14.dp(), 9.dp(), 14.dp(), 9.dp())
        stateListAnimator = null
        backgroundTintList = null
        setTextColor(if (primary) Color.WHITE else Color.rgb(47, 111, 106))
        background = if (primary) {
            roundedBackground(Color.rgb(47, 111, 106), 22)
        } else {
            roundedBackground(Color.TRANSPARENT, 22, Color.rgb(205, 213, 208), 1)
        }
    }

    private fun weightedButtonParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = 3.dp()
            marginEnd = 3.dp()
        }

    fun hidePanel(animate: Boolean = true) {
        val view = panelView ?: return
        panelView = null
        approvalCountdownJob?.cancel()
        approvalCountdownJob = null
        panelScope?.cancel()
        panelScope = null
        view.animate().cancel()
        val finish = {
            removeViewSafely(view)
            runtime.state.setPanelVisible(false)
            dotView?.visibility = View.VISIBLE
            updateDotState(runtime.state.visualState.value)
        }
        if (animate) {
            view.animate()
                .translationY(view.height.toFloat())
                .alpha(0f)
                .setDuration(200)
                .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
                .withEndAction { finish() }
                .start()
        } else {
            finish()
        }
    }

    private fun removeViewSafely(view: View) {
        if (!view.isAttachedToWindow) return
        try {
            windowManager.removeView(view)
        } catch (_: IllegalArgumentException) {
            // The window was already removed by the system.
        } catch (_: SecurityException) {
            // Permission was revoked while the window was visible.
        }
    }

    fun destroy() {
        hidePanel(animate = false)
        approvalCountdownJob?.cancel()
        approvalCountdownJob = null
        stateJob?.cancel()
        dotAnimator?.cancel()
        snapAnimator?.cancel()
        colorAnimator?.cancel()
        pulseAnimator?.cancel()
        dotView?.let(::removeViewSafely)
        dotView = null
        dotParams = null
        scope.cancel()
    }

    private fun Int.dp(): Int = (this * service.resources.displayMetrics.density).roundToInt()
}
