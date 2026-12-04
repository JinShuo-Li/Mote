package com.moteagent.mote.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.moteagent.mote.BuildConfig
import com.moteagent.mote.MoteRuntime
import com.moteagent.mote.moteRuntime
import com.moteagent.mote.network.LinkState
import com.moteagent.mote.network.protocol.ActionRequestData
import com.moteagent.mote.network.protocol.ActionResultData
import com.moteagent.mote.network.protocol.MoteProtocol
import com.moteagent.mote.network.protocol.UiTreeData
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MoteAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var runtime: MoteRuntime
    private lateinit var collector: UiTreeCollector
    private lateinit var feedback: ActionFeedbackOverlay
    private lateinit var executor: ActionExecutor
    private var captureJob: Job? = null
    @Volatile private var lastTree: UiTreeData? = null
    private var lastPublishedId: String? = null

    /** Incremented on every relevant accessibility event. */
    private val screenSignals = MutableStateFlow(0L)

    override fun onServiceConnected() {
        super.onServiceConnected()
        runtime = moteRuntime
        collector = UiTreeCollector(this)
        feedback = ActionFeedbackOverlay(this)
        executor = ActionExecutor(this, runtime, { lastTree }, feedback)
        instance = this
        runtime.state.addLog("Accessibility service connected; screen context is off by default")
        scope.launch {
            runtime.client.status.collect { status ->
                if (status.state == LinkState.READY) {
                    // A fresh connection needs the current tree even if the
                    // content hash matches what we sent before.
                    lastPublishedId = null
                    publishLastTree()
                }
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
            -> {
                screenSignals.value = screenSignals.value + 1
                scheduleCapture()
            }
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

    fun scheduleCapture(delayMs: Long = 120) {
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
            delay(80)
            captureAndPublish()
        }
    }

    fun clearScreen() {
        lastTree = null
        lastPublishedId = null
    }

    suspend fun execute(request: ActionRequestData): ActionResultData = executor.execute(request)

    fun latestTree(): UiTreeData? = lastTree

    /**
     * Wait for the UI to actually settle after an action instead of sleeping a
     * fixed 180 ms and hoping. Returns the newest tree whose content hash
     * differs from [previousId], or the current tree on timeout.
     */
    suspend fun awaitScreenChange(previousId: String?, timeoutMs: Long): UiTreeData? {
        delay(120)
        var latest = captureQuiet()
        if (latest != null && latest.screenId != previousId) return latest

        val start = screenSignals.value
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val remaining = deadline - SystemClock.uptimeMillis()
            withTimeoutOrNull(remaining.coerceAtLeast(1)) {
                screenSignals.first { it != start }
            }
            delay(90)
            latest = captureQuiet() ?: latest
            if (latest != null && latest.screenId != previousId) return latest
        }
        return latest
    }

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

    private fun captureQuiet(): UiTreeData? {
        if (!runtime.settings.screenContextEnabled) return null
        val tree = collector.capture() ?: return null
        lastTree = tree
        if (BuildConfig.DEBUG) {
            runCatching {
                File(filesDir, "dot_last_tree.json").writeText(
                    MoteProtocol.json.encodeToString(UiTreeData.serializer(), tree),
                )
            }
        }
        return tree
    }

    private fun captureAndPublish() {
        captureQuiet() ?: return
        publishLastTree()
    }

    private fun publishLastTree() {
        val tree = lastTree ?: return
        if (runtime.client.status.value.state != LinkState.READY) return
        if (tree.screenId == lastPublishedId) return
        if (runtime.client.sendUiTree(tree)) lastPublishedId = tree.screenId
    }

    companion object {
        @Volatile
        var instance: MoteAccessibilityService? = null
            private set
    }
}
