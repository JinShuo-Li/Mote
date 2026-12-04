package com.moteagent.mote.overlay

import android.app.Service
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.moteagent.mote.MoteRuntime
import com.moteagent.mote.state.ApprovalPhase
import com.moteagent.mote.state.ApprovalPolicy
import com.moteagent.mote.state.ApprovalUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class ApprovalOverlay(
    private val service: Service,
    private val runtime: MoteRuntime,
) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var approvalView: FrameLayout? = null
    private var countdownView: TextView? = null
    private var countdownJob: Job? = null
    private var shownKey = ""

    init {
        scope.launch { runtime.state.approval.collect { render(it) } }
    }

    private fun render(state: ApprovalUiState?) {
        if (debugSuppressed) return
        if (state == null || state.phase != ApprovalPhase.ACTIVE) {
            val wasVisible = approvalView != null
            hide()
            if (wasVisible && state?.phase == ApprovalPhase.EXPIRED) {
                Toast.makeText(service, state.message.ifBlank { "Approval expired" }, Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (ApprovalPolicy.isExpired(state.request)) {
            runtime.expireApproval(state.request.requestId, state.request.turnId)
            return
        }
        if (!Settings.canDrawOverlays(service)) return
        val key = "${state.request.requestId}:${state.request.turnId}"
        if (approvalView != null && shownKey == key) {
            updateCountdown(state)
            return
        }
        hide()
        show(state, key)
    }

    private fun show(state: ApprovalUiState, key: String) {
        val request = state.request
        val metrics = service.resources.displayMetrics
        val scrim = FrameLayout(service).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            isClickable = true
            isFocusable = true
        }
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22.dp(), 20.dp(), 22.dp(), 18.dp())
            background = GradientDrawable().apply {
                setColor(Color.rgb(247, 245, 239))
                cornerRadius = 24.dp().toFloat()
            }
            elevation = 18.dp().toFloat()
        }
        val content = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(service).apply {
            text = "High-Risk Approval · ${request.riskLevel.uppercase()}"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(163, 68, 94))
        })
        content.addView(TextView(service).apply {
            text = request.title
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(36, 51, 49))
            setPadding(0, 8.dp(), 0, 8.dp())
        })
        content.addView(detailText("Risk Reason\n${request.reason}"))
        if (!request.summary.isNullOrBlank()) content.addView(detailText("Summary\n${request.summary}"))
        content.addView(detailText("Pending Action\n${ApprovalPolicy.describeAction(request.action)}"))
        content.addView(detailText("Client only presents approval; it does not execute yet. Approval applies once only."))
        content.addView(detailText("request_id: ${request.requestId}\nturn_id: ${request.turnId}\nexpires_at: ${request.expiresAt}"))
        val scroll = ScrollView(service).apply { addView(content) }
        card.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val countdown = TextView(service).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(163, 68, 94))
            gravity = Gravity.CENTER
            setPadding(0, 12.dp(), 0, 8.dp())
        }
        card.addView(countdown)
        val reject = Button(service).apply {
            text = "Deny"
            isAllCaps = false
            setOnClickListener {
                if (!runtime.respondToApproval(approved = false)) {
                    Toast.makeText(service, "Approval expired; response not sent", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val approve = Button(service).apply {
            text = "Approve (Once)"
            isAllCaps = false
            setOnClickListener {
                if (!runtime.respondToApproval(approved = true)) {
                    Toast.makeText(service, "Approval expired; response not sent", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val buttons = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(reject, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(approve, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        card.addView(buttons)
        scrim.addView(
            card,
            FrameLayout.LayoutParams(
                (metrics.widthPixels * 0.92f).roundToInt(),
                (metrics.heightPixels * 0.72f).roundToInt(),
                Gravity.CENTER,
            ),
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            0,
            PixelFormat.TRANSLUCENT,
        )
        try {
            windowManager.addView(scrim, params)
            approvalView = scrim
            countdownView = countdown
            shownKey = key
            startCountdown(state)
        } catch (error: SecurityException) {
            runtime.state.addLog("Failed to create approval overlay: ${error.message ?: "Missing permission"}")
        } catch (error: RuntimeException) {
            runtime.state.addLog("Failed to create approval overlay: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun detailText(value: String): TextView = TextView(service).apply {
        text = value
        textSize = 14f
        setTextColor(Color.rgb(54, 67, 63))
        setPadding(0, 7.dp(), 0, 7.dp())
    }

    private fun startCountdown(state: ApprovalUiState) {
        countdownJob?.cancel()
        countdownJob = scope.launch {
            while (true) {
                val remaining = ApprovalPolicy.remainingSeconds(state.expiresAt)
                if (remaining <= 0) {
                    runtime.expireApproval(state.request.requestId, state.request.turnId)
                    break
                }
                countdownView?.text = "${remaining}s remaining · Auto-denies on expiry"
                delay(200)
            }
        }
    }

    private fun updateCountdown(state: ApprovalUiState) {
        val remaining = ApprovalPolicy.remainingSeconds(state.expiresAt)
        countdownView?.text = "${remaining}s remaining · Auto-denies on expiry"
        if (remaining <= 0) runtime.expireApproval(state.request.requestId, state.request.turnId)
    }

    private fun hide() {
        countdownJob?.cancel()
        countdownJob = null
        approvalView?.let { view ->
            if (view.isAttachedToWindow) {
                try {
                    windowManager.removeView(view)
                } catch (_: IllegalArgumentException) {
                    // Already removed by the system.
                } catch (_: SecurityException) {
                    // Overlay permission was revoked.
                }
            }
        }
        approvalView = null
        countdownView = null
        shownKey = ""
    }

    fun destroy() {
        hide()
        scope.cancel()
    }

    private fun Int.dp(): Int = (this * service.resources.displayMetrics.density).roundToInt()

    companion object {
        /** Debug-only hook so the panel approval card can be exercised alone. */
        @Volatile
        var debugSuppressed: Boolean = false
    }
}
