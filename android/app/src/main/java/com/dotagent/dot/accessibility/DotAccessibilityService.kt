package com.dotagent.dot.accessibility

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.dotagent.dot.BuildConfig
import com.dotagent.dot.DotRuntime
import com.dotagent.dot.network.protocol.DotProtocol
import java.io.File
import com.dotagent.dot.dotRuntime
import com.dotagent.dot.network.LinkState
import com.dotagent.dot.network.protocol.ActionRequestData
import com.dotagent.dot.network.protocol.ActionResultData
import com.dotagent.dot.network.protocol.UiTreeData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class DotAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var runtime: DotRuntime
    private lateinit var collector: UiTreeCollector
    private lateinit var feedback: ActionFeedbackOverlay
    private lateinit var executor: ActionExecutor
    private var captureJob: Job? = null
    private var lastTree: UiTreeData? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        runtime = dotRuntime
        collector = UiTreeCollector(this)
        feedback = ActionFeedbackOverlay(this)
        executor = ActionExecutor(this, runtime, { lastTree }, feedback)
        instance = this
        runtime.state.addLog("无障碍服务已连接；屏幕感知默认关闭")
        scope.launch {
            runtime.client.status.collect { status ->
                if (status.state == LinkState.READY) publishLastTree()
            }
        }
        scheduleCapture(0)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            -> scheduleCapture()
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        captureJob?.cancel()
        if (::feedback.isInitialized) feedback.destroy()
        scope.cancel()
        super.onDestroy()
    }

    fun scheduleCapture(delayMs: Long = 250) {
        if (!::runtime.isInitialized) return
        if (!runtime.settings.screenContextEnabled) return
        captureJob?.cancel()
        captureJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            captureAndPublish()
        }
    }

    fun refreshScreen() {
        captureJob?.cancel()
        scope.launch {
            delay(150)
            captureAndPublish()
        }
    }

    fun clearScreen() {
        lastTree = null
    }

    suspend fun execute(request: ActionRequestData): ActionResultData = executor.execute(request)

    fun latestTree(): UiTreeData? = lastTree

    /** Debug-only visual smoke test; the real path uses the same overlay methods. */
    fun demoFeedback() {
        val metrics = resources.displayMetrics
        feedback.beginAction()
        feedback.showTap(metrics.widthPixels / 2, metrics.heightPixels / 2)
        feedback.showSwipe(
            metrics.widthPixels / 4,
            metrics.heightPixels * 2 / 3,
            metrics.widthPixels * 3 / 4,
            metrics.heightPixels * 2 / 3,
            650,
        )
        scope.launch {
            delay(1_600)
            feedback.endAction()
        }
    }

    private fun captureAndPublish() {
        if (!runtime.settings.screenContextEnabled) return
        val tree = collector.capture() ?: return
        lastTree = tree
        if (BuildConfig.DEBUG) {
            runCatching {
                File(filesDir, "dot_last_tree.json").writeText(
                    DotProtocol.json.encodeToString(UiTreeData.serializer(), tree),
                )
            }
        }
        publishLastTree()
    }

    private fun publishLastTree() {
        val tree = lastTree ?: return
        if (runtime.client.status.value.state != LinkState.READY) return
        runtime.client.sendUiTree(tree)
    }

    companion object {
        @Volatile
        var instance: DotAccessibilityService? = null
            private set
    }
}
