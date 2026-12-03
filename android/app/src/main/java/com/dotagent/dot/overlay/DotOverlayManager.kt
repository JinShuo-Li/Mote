package com.dotagent.dot.overlay

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.dotagent.dot.DotRuntime
import com.dotagent.dot.markdown.MarkdownTextView
import com.dotagent.dot.network.LinkState
import com.dotagent.dot.state.ChatMessage
import com.dotagent.dot.state.DotVisualState
import com.dotagent.dot.voice.VoiceInputActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

class DotOverlayManager(
    private val service: Service,
    private val runtime: DotRuntime,
) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var panelScope: CoroutineScope? = null
    private var dotView: FrameLayout? = null
    private var dotParams: WindowManager.LayoutParams? = null
    private var dotBackground: GradientDrawable? = null
    private var dotBadge: TextView? = null
    private var dotAnimator: ObjectAnimator? = null
    private var snapAnimator: ValueAnimator? = null
    private var panelView: LinearLayout? = null

    init {
        scope.launch { runtime.state.visualState.collect { updateDotState(it) } }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showDot() {
        if (!Settings.canDrawOverlays(service)) {
            runtime.state.addLog("无法显示悬浮球：未授予悬浮窗权限")
            return
        }
        if (dotView != null) return
        val size = 58.dp()
        val background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(56, 102, 101))
            setStroke(2.dp(), Color.argb(180, 255, 255, 255))
        }
        val center = TextView(service).apply {
            text = "●"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(247, 245, 239))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val badge = TextView(service).apply {
            text = "!"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(163, 68, 94))
            visibility = View.GONE
        }
        val view = FrameLayout(service).apply {
            this.background = background
            contentDescription = "Dot，待命。拖动调整位置，点击展开面板。"
            addView(center, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(
                badge,
                FrameLayout.LayoutParams(22.dp(), 22.dp(), Gravity.TOP or Gravity.END).apply {
                    topMargin = (-2).dp()
                    marginEnd = (-2).dp()
                },
            )
        }
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (service.resources.displayMetrics.widthPixels - size - 12.dp()).coerceAtLeast(0)
            y = service.resources.displayMetrics.heightPixels / 3
        }
        view.setOnTouchListener(DotTouchListener(view))
        try {
            windowManager.addView(view, params)
            dotView = view
            dotParams = params
            dotBackground = background
            dotBadge = badge
            updateDotState(runtime.state.visualState.value)
        } catch (error: SecurityException) {
            runtime.state.addLog("悬浮球创建失败：${error.message ?: "权限不足"}")
        }
    }

    private inner class DotTouchListener(private val view: View) : View.OnTouchListener {
        private var initialX = 0
        private var initialY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var moved = false
        private val touchSlop = ViewConfiguration.get(service).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val params = dotParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                    if (moved) {
                        params.x = initialX + dx.roundToInt()
                        params.y = initialY + dy.roundToInt()
                        constrainToScreen(params, view)
                        windowManager.updateViewLayout(view, params)
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) snapToEdge(view) else showPanel()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    snapToEdge(view)
                    return true
                }
            }
            return false
        }
    }

    private fun snapToEdge(view: View) {
        val params = dotParams ?: return
        val width = service.resources.displayMetrics.widthPixels
        val targetX = if (params.x + view.width / 2 < width / 2) {
            8.dp()
        } else {
            (width - view.width - 8.dp()).coerceAtLeast(0)
        }
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 180
            addUpdateListener { animator ->
                if (view.isAttachedToWindow) {
                    params.x = animator.animatedValue as Int
                    windowManager.updateViewLayout(view, params)
                }
            }
            start()
        }
    }

    private fun constrainToScreen(params: WindowManager.LayoutParams, view: View) {
        val metrics = service.resources.displayMetrics
        params.x = params.x.coerceIn(0, (metrics.widthPixels - view.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (metrics.heightPixels - view.height).coerceAtLeast(0))
    }

    private fun updateDotState(state: DotVisualState) {
        val view = dotView ?: return
        val color = when (state) {
            DotVisualState.IDLE -> Color.rgb(56, 102, 101)
            DotVisualState.BUSY -> Color.rgb(176, 123, 63)
            DotVisualState.ATTENTION -> Color.rgb(163, 68, 94)
        }
        dotBackground?.setColor(color)
        dotBadge?.visibility = if (state == DotVisualState.ATTENTION) View.VISIBLE else View.GONE
        view.contentDescription = when (state) {
            DotVisualState.IDLE -> "Dot，待命呼吸。点击展开面板。"
            DotVisualState.BUSY -> "Dot，正在思考或执行。点击展开面板。"
            DotVisualState.ATTENTION -> "Dot，收到新简报。点击展开面板。"
        }
        dotAnimator?.cancel()
        dotAnimator = ObjectAnimator.ofFloat(view, View.ALPHA, if (state == DotVisualState.IDLE) 0.55f else 0.72f, 1f).apply {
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

    @Suppress("DEPRECATION")
    fun showPanel() {
        if (!Settings.canDrawOverlays(service)) return
        if (panelView != null) return
        runtime.state.markPushRead()
        val context = service
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dp(), 14.dp(), 18.dp(), 18.dp())
            background = GradientDrawable().apply {
                setColor(Color.rgb(247, 245, 239))
                cornerRadius = 24.dp().toFloat()
                setStroke(1.dp(), Color.rgb(214, 218, 211))
            }
            elevation = 12.dp().toFloat()
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "Dot"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(36, 51, 49))
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(panelButton("关闭").apply { setOnClickListener { hidePanel() } })
        root.addView(header)

        val status = TextView(context).apply {
            textSize = 13f
            setTextColor(Color.rgb(73, 87, 83))
            setPadding(0, 4.dp(), 0, 10.dp())
        }
        root.addView(status)

        val messageList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { addView(messageList) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val input = EditText(context).apply {
            hint = "输入指令，或使用系统语音识别"
            textSize = 15f
            minLines = 2
            maxLines = 4
            setRawInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
            )
            setText(runtime.state.voiceDraft.value)
            setSelection(text.length)
        }
        root.addView(input)

        val send = panelButton("发送")
        val voice = panelButton("语音")
        val stop = panelButton("停止")
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(send, weightedButtonParams())
            addView(voice, weightedButtonParams())
            addView(stop, weightedButtonParams())
        }
        root.addView(buttons)
        root.addView(
            TextView(context).apply {
                text = "安全模式：无无障碍权限，所有手机 UI 动作均忽略"
                textSize = 11f
                setTextColor(Color.rgb(90, 99, 94))
                setPadding(0, 8.dp(), 0, 0)
            },
        )

        send.setOnClickListener {
            try {
                if (runtime.sendMessage(input.text.toString())) {
                    input.text.clear()
                } else {
                    Toast.makeText(context, "尚未连接后端", Toast.LENGTH_SHORT).show()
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
            (service.resources.displayMetrics.heightPixels * 0.56f).roundToInt(),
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
        } catch (error: SecurityException) {
            runtime.state.addLog("交互面板创建失败：${error.message ?: "权限不足"}")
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
            combine(runtime.client.status, runtime.state.agentStatus) { link, agent ->
                Triple(link, agent.state, agent.detail)
            }.collect { (link, agentState, detail) ->
                status.text = "${link.detail} · $agentState $detail"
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

    private fun renderMessages(container: LinearLayout, scroll: ScrollView, messages: List<ChatMessage>) {
        container.removeAllViews()
        if (messages.isEmpty()) {
            container.addView(TextView(service).apply {
                text = "暂无对话。发送一条安全指令试试。"
                setTextColor(Color.rgb(90, 99, 94))
            })
            return
        }
        messages.takeLast(30).forEach { message ->
            val block = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 8.dp(), 0, 8.dp())
            }
            block.addView(TextView(service).apply {
                text = buildString {
                    append(if (message.fromUser) "你" else "Dot")
                    if (message.detail.isNotBlank()) append(" · ${message.detail}")
                }
                textSize = 12f
                setTextColor(Color.rgb(73, 87, 83))
            })
            block.addView(MarkdownTextView(service).apply {
                if (message.fromUser) {
                    text = message.text
                    setTextColor(Color.rgb(56, 102, 101))
                } else {
                    setMarkdown(message.text)
                }
                setPadding(0, 2.dp(), 0, 0)
            })
            container.addView(block)
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun panelButton(label: String): Button = Button(service).apply {
        text = label
        isAllCaps = false
        textSize = 13f
    }

    private fun weightedButtonParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = 2.dp()
            marginEnd = 2.dp()
        }

    fun hidePanel() {
        panelScope?.cancel()
        panelScope = null
        panelView?.let(::removeViewSafely)
        panelView = null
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
        hidePanel()
        dotAnimator?.cancel()
        snapAnimator?.cancel()
        dotView?.let(::removeViewSafely)
        dotView = null
        dotParams = null
        dotBadge = null
        dotBackground = null
        scope.cancel()
    }

    private fun Int.dp(): Int = (this * service.resources.displayMetrics.density).roundToInt()
}
