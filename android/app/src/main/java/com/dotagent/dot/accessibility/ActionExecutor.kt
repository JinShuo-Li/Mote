package com.dotagent.dot.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.view.accessibility.AccessibilityNodeInfo
import com.dotagent.dot.DotRuntime
import com.dotagent.dot.network.protocol.ActionRequestData
import com.dotagent.dot.network.protocol.ActionResultData
import com.dotagent.dot.network.protocol.UiTreeData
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
    private val service: DotAccessibilityService,
    private val runtime: DotRuntime,
    private val latestTree: () -> UiTreeData?,
    private val feedback: ActionFeedbackOverlay,
) {
    private val recent = object : LruCache<String, ActionResultData>(24) {}
    private var lastActionAt = 0L

    suspend fun execute(request: ActionRequestData): ActionResultData {
        recent.get(request.actionId)?.let { return it }
        if (!runtime.settings.uiControlEnabled) {
            return failure(request.actionId, "客户端未开启“允许 Dot 操作手机”")
        }
        if (!runtime.settings.screenContextEnabled) {
            return failure(request.actionId, "客户端未开启屏幕感知")
        }
        val before = latestTree()
        if (before == null) {
            return failure(request.actionId, "没有可用的屏幕信息")
        }
        val action = request.action
        if (!action.screenId.isNullOrBlank() && action.screenId != before.screenId) {
            return failure(request.actionId, "屏幕已变化，动作已拒绝")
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
                        else -> Result(false, "不支持的动作：${action.type}")
                    }
                } catch (error: Exception) {
                    Result(false, error.message ?: "动作执行异常")
                }
            }
            if (!result.ok) return failure(request.actionId, result.error ?: "动作执行失败")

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
        if (x == null || y == null) return Result(false, "tap 缺少坐标")
        if (!insideScreen(x, y, tree)) return Result(false, "点击坐标超出屏幕")
        val node = nodeId?.let { id -> tree.nodes.firstOrNull { it.id == id } }
        if (node != null) {
            val tolerance = (24 * service.resources.displayMetrics.density).toInt()
            if (abs(node.center.x - x) > tolerance || abs(node.center.y - y) > tolerance) {
                return Result(false, "点击坐标与节点 $nodeId 的中心不一致")
            }
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val ok = dispatch(path, 60)
        return Result(ok, if (ok) null else "点击手势被系统取消")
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
            return Result(false, "swipe 缺少坐标")
        }
        if (!insideScreen(startX, startY, tree) || !insideScreen(endX, endY, tree)) {
            return Result(false, "滑动坐标超出屏幕")
        }
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        val ok = dispatch(path, durationMs.coerceIn(80, 2_000).toLong())
        return Result(ok, if (ok) null else "滑动手势被系统取消")
    }

    private fun performInput(text: String, submit: Boolean): Result {
        if (text.length > 4_000) return Result(false, "输入文本超过 4000 字符")
        val root = service.rootInActiveWindow ?: return Result(false, "没有活动窗口")
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return Result(false, "没有获得焦点的输入框")
        if (focused.isPassword) return Result(false, "拒绝向密码框输入")
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
            return Result(false, "输入框拒绝写入")
        }
        if (submit) {
            if (Build.VERSION.SDK_INT < 30) {
                return Result(false, "当前 Android 版本不支持自动提交，请输入后手动确认")
            }
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return Result(true, null)
    }

    private fun performGlobal(action: Int): Result {
        val ok = service.performGlobalAction(action)
        return Result(ok, if (ok) null else "系统未执行该全局动作")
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
        if (launch == null) return Result(false, "找不到目标应用")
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
