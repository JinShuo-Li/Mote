package com.moteagent.mote.accessibility

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.PowerManager
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.moteagent.mote.network.protocol.MoteProtocol
import com.moteagent.mote.network.protocol.ForegroundApp
import com.moteagent.mote.network.protocol.NodeBounds
import com.moteagent.mote.network.protocol.NodeCenter
import com.moteagent.mote.network.protocol.ScreenSize
import com.moteagent.mote.network.protocol.UiNode
import com.moteagent.mote.network.protocol.UiTreeData
import java.security.MessageDigest
import java.util.ArrayDeque

/**
 * Converts the active accessibility window into the compact wire tree.
 *
 * This class never stores passwords or content from sensitive windows. It also
 * caps the number of nodes so a pathological layout cannot exhaust the phone or
 * the Pi.
 */
class UiTreeCollector(
    private val service: AccessibilityService,
    private val maxNodes: Int = 120,
) {
    private val density = service.resources.displayMetrics.density
    private val sensitivePackages = setOf(
        "com.android.systemui",
        "com.google.android.apps.authenticator2",
        "com.microsoft.authenticator",
        "com.bitwarden",
        "com.lastpass",
        "com.onepassword",
        "com.dashlane",
        "com.agilebits.onepassword",
        "com.icbc",
        "com.chinamworld.main",
        "com.ccb.longjiang",
        "com.bankcomm",
        "com.cmbchina",
        "com.unionpay",
    )

    fun capture(): UiTreeData? {
        if (!isInteractive()) return null
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) return null

        val root = service.rootInActiveWindow ?: return null
        val packageName = root.packageName?.toString().orEmpty()
        val appName = resolveAppName(packageName)
        val size = screenSize()
        val capturedAt = MoteProtocol.utcNow()

        if (isSensitive(packageName)) {
            return UiTreeData(
                screenId = contentId(packageName, size, emptyList(), secure = true),
                capturedAt = capturedAt,
                app = ForegroundApp(packageName, appName),
                screen = size,
                nodes = emptyList(),
                truncated = false,
                nodeCount = 0,
                secureWindow = true,
            )
        }

        val nodes = ArrayList<UiNode>(maxNodes)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var truncated = false

        while (queue.isNotEmpty()) {
            if (nodes.size >= maxNodes) {
                truncated = true
                break
            }
            val node = queue.removeFirst()
            visited += 1
            if (visited > 600) {
                truncated = true
                break
            }

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val editable = node.isEditable
            val clickable = node.isClickable
            val password = node.isPassword
            val visible = node.isVisibleToUser

            if (visible && (text.isNotEmpty() || desc.isNotEmpty() || clickable || editable)) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (bounds.width() > 0 && bounds.height() > 0) {
                    nodes.add(
                        UiNode(
                            id = "n-${nodes.size + 1}",
                            text = if (password) "" else text.take(200),
                            desc = if (password) "" else desc.take(200),
                            className = node.className?.toString().orEmpty().take(200),
                            clickable = clickable,
                            enabled = node.isEnabled,
                            editable = editable,
                            focused = node.isFocused,
                            password = password,
                            bounds = NodeBounds(
                                left = bounds.left,
                                top = bounds.top,
                                right = bounds.right,
                                bottom = bounds.bottom,
                            ),
                            center = NodeCenter(bounds.centerX(), bounds.centerY()),
                        ),
                    )
                }
            }

            val childCount = node.childCount
            for (index in 0 until childCount) {
                node.getChild(index)?.let(queue::addLast)
            }
        }

        return UiTreeData(
            screenId = contentId(packageName, size, nodes, secure = false),
            capturedAt = capturedAt,
            app = ForegroundApp(packageName, appName),
            screen = size,
            nodes = nodes,
            truncated = truncated,
            nodeCount = nodes.size,
            secureWindow = false,
        )
    }

    /**
     * Stable content hash. Using a timestamp made every capture look like a new
     * screen even when nothing changed, which defeated client-side dedupe and
     * made the server reject in-flight actions for no reason.
     */
    private fun contentId(
        packageName: String,
        size: ScreenSize,
        nodes: List<UiNode>,
        secure: Boolean,
    ): String {
        val builder = StringBuilder(1024)
        builder.append(packageName).append('|')
            .append(size.width).append('x').append(size.height).append('@')
            .append(size.rotation).append('|').append(secure).append('|')
        for (node in nodes) {
            builder.append(node.id).append(':')
                .append(node.text).append(':')
                .append(node.desc).append(':')
                .append(node.className).append(':')
                .append(node.clickable).append(':')
                .append(node.enabled).append(':')
                .append(node.editable).append(':')
                .append(node.bounds?.left).append(',')
                .append(node.bounds?.top).append(',')
                .append(node.bounds?.right).append(',')
                .append(node.bounds?.bottom).append('|')
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(builder.toString().toByteArray(Charsets.UTF_8))
        return "scr-" + digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun isInteractive(): Boolean {
        val power = service.getSystemService(PowerManager::class.java) ?: return true
        return power.isInteractive
    }

    private fun isSensitive(packageName: String): Boolean =
        sensitivePackages.any { packageName == it || packageName.startsWith("$it.") }

    private fun resolveAppName(packageName: String): String {
        if (packageName.isEmpty()) return ""
        return try {
            val info = service.packageManager.getApplicationInfo(packageName, 0)
            service.packageManager.getApplicationLabel(info).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): ScreenSize {
        val metrics = service.resources.displayMetrics
        // AccessibilityService is not a visual context on Android 11+, so
        // Context.getDisplay() throws. The legacy defaultDisplay still exposes
        // rotation from a service context.
        val windowManager = service.getSystemService(WindowManager::class.java)
        val rotation = windowManager?.defaultDisplay?.rotation ?: 0
        return ScreenSize(metrics.widthPixels, metrics.heightPixels, rotation)
    }
}
