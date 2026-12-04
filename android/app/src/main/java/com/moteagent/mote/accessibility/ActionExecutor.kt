package com.moteagent.mote.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.view.accessibility.AccessibilityNodeInfo
import com.moteagent.mote.MoteRuntime
import com.moteagent.mote.network.protocol.ActionRequestData
import com.moteagent.mote.network.protocol.ActionResultData
import com.moteagent.mote.network.protocol.UiTreeData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Executes only actions that arrived through the authenticated WebSocket while
 * both the server flag and the local user switch are enabled. Every action is
 * validated against the latest screen tree before it runs.
 */
class ActionExecutor(
    private val service: MoteAccessibilityService,
    private val runtime: MoteRuntime,
    private val latestTree: () -> UiTreeData?,
    private val feedback: ActionFeedbackOverlay,
) {
    private val recent = object : LruCache<String, ActionResultData>(24) {}
    private var lastActionAt = 0L

    suspend fun execute(request: ActionRequestData): ActionResultData {
        recent.get(request.actionId)?.let { return it }
        if (!runtime.settings.uiControlEnabled) {
            return failure(request.actionId, "Client has 'Allow Mote to control device' disabled")
        }
        if (!runtime.settings.screenContextEnabled) {
            return failure(request.actionId, "Client has screen context disabled")
        }
        val before = latestTree()
        if (before == null) {
            return failure(request.actionId, "No screen snapshot available")
        }
        val action = request.action
        if (!action.screenId.isNullOrBlank() && action.screenId != before.screenId) {
            return failure(request.actionId, "Screen changed; action rejected")
        }

        val now = System.currentTimeMillis()
        if (now - lastActionAt < 350) delay(350 - (now - lastActionAt))
        lastActionAt = System.currentTimeMillis()

        try {
            val result = withContext(Dispatchers.Main) {
                feedback.beginAction()
                // Show the light mark before the gesture so it acts as a visual
                // guide for exactly where Dot is about to act.
                when (action.type) {
                    "tap" -> {
                        val x = action.x
                        val y = action.y
                        if (x != null && y != null) feedback.showTap(x, y)
                    }
                    "swipe" -> {
                        val startX = action.startX
                        val startY = action.startY
                        val endX = action.endX
                        val endY = action.endY
                        if (startX != null && startY != null && endX != null && endY != null) {
                            feedback.showSwipe(startX, startY, endX, endY, action.durationMs)
                        }
                    }
                }
                try {
                    when (action.type) {
                        "tap" -> performTap(action.x, action.y, action.nodeId, before)
                        "swipe" -> performSwipe(
                            action.startX,
                            action.startY,
                            action.endX,
                            action.endY,
                            action.durationMs,
                            before,
                        )
                        "input_text" -> performInput(action.text.orEmpty(), action.submit)
                        "back" -> performGlobal(AccessibilityService.GLOBAL_ACTION_BACK)
                        "home" -> performGlobal(AccessibilityService.GLOBAL_ACTION_HOME)
                        "open_app" -> performOpenApp(action.`package`, action.appName)
                        else -> Result(false, "Unsupported action: ${action.type}")
                    }
                } catch (error: Exception) {
                    Result(false, error.message ?: "Action execution error")
                }
            }
            if (!result.ok) return failure(request.actionId, result.error ?: "Action execution failed")

            val timeoutMs = when (action.type) {
                "open_app" -> 2_500L
                "swipe" -> 1_200L
                "input_text" -> 1_000L
                else -> 800L
            }
            val after = withContext(Dispatchers.Main) {
                service.awaitScreenChange(before.screenId, timeoutMs)
            } ?: before
            val changed = before.screenId != after.screenId
            val payload = ActionResultData(
                actionId = request.actionId,
                status = "ok",
                error = null,
                screenChanged = changed,
                uiTree = after,
            )
            recent.put(request.actionId, payload)
            return payload
        } finally {
            feedback.endAction()
        }
    }

    private suspend fun performTap(
        x: Int?,
        y: Int?,
        nodeId: String?,
        tree: UiTreeData,
    ): Result {
        if (x == null || y == null) return Result(false, "tap missing coordinates")
        if (!insideScreen(x, y, tree)) return Result(false, "Tap coordinates out of screen bounds")
        val node = nodeId?.let { id -> tree.nodes.firstOrNull { it.id == id } }
        if (node != null) {
            val tolerance = (24 * service.resources.displayMetrics.density).toInt()
            if (abs(node.center.x - x) > tolerance || abs(node.center.y - y) > tolerance) {
                return Result(false, "Tap coordinates do not match center of node $nodeId")
            }
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val ok = dispatch(path, 60)
        return Result(ok, if (ok) null else "Tap gesture cancelled by system")
    }

    private suspend fun performSwipe(
        startX: Int?,
        startY: Int?,
        endX: Int?,
        endY: Int?,
        durationMs: Int,
        tree: UiTreeData,
    ): Result {
        if (startX == null || startY == null || endX == null || endY == null) {
            return Result(false, "swipe missing coordinates")
        }
        if (!insideScreen(startX, startY, tree) || !insideScreen(endX, endY, tree)) {
            return Result(false, "Swipe coordinates out of screen bounds")
        }
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        val ok = dispatch(path, durationMs.coerceIn(80, 2_000).toLong())
        return Result(ok, if (ok) null else "Swipe gesture cancelled by system")
    }

    private fun performInput(text: String, submit: Boolean): Result {
        if (text.length > 4_000) return Result(false, "Input text exceeds 4000 characters")
        val root = service.rootInActiveWindow ?: return Result(false, "No active window")
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return Result(false, "No focused input field")
        if (focused.isPassword) return Result(false, "Refused to type into password field")
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
            return Result(false, "Input field rejected text")
        }
        if (submit) {
            if (Build.VERSION.SDK_INT < 30) {
                return Result(false, "Auto-submit is not supported on this Android version; submit manually")
            }
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return Result(true, null)
    }

    private fun performGlobal(action: Int): Result {
        val ok = service.performGlobalAction(action)
        return Result(ok, if (ok) null else "System did not perform global action")
    }

    private fun performOpenApp(packageName: String?, appName: String?): Result {
        val manager = service.packageManager
        var launch = packageName?.let { manager.getLaunchIntentForPackage(it) }
        if (launch == null && !appName.isNullOrBlank()) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val match = manager.queryIntentActivities(intent, 0).firstOrNull { info ->
                info.loadLabel(manager).toString().contains(appName, ignoreCase = true)
            }
            if (match != null) {
                launch = manager.getLaunchIntentForPackage(match.activityInfo.packageName)
            }
        }
        if (launch == null) return Result(false, "Target app not found")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        service.startActivity(launch)
        return Result(true, null)
    }

    private suspend fun dispatch(path: Path, durationMs: Long): Boolean =
        suspendCancellableCoroutine { continuation ->
            val gesture = GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(1)),
                )
                .build()
            val accepted = service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                },
                null,
            )
            if (!accepted && continuation.isActive) continuation.resume(false)
        }

    private fun insideScreen(x: Int, y: Int, tree: UiTreeData): Boolean {
        val size = tree.screen ?: return true
        return x in 0..size.width && y in 0..size.height
    }

    private fun failure(actionId: String, message: String): ActionResultData =
        ActionResultData(
            actionId = actionId,
            status = "failed",
            error = message,
            screenChanged = false,
            uiTree = null,
        )

    private data class Result(val ok: Boolean, val error: String?)
}
