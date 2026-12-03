package com.dotagent.dot.accessibility

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.dotagent.dot.DotApplication
import com.dotagent.dot.debug.DotFixtureActivity
import com.dotagent.dot.network.protocol.ActionRequestData
import com.dotagent.dot.network.protocol.ActionResultData
import com.dotagent.dot.network.protocol.ActionSpec
import com.dotagent.dot.network.protocol.DotProtocol
import com.dotagent.dot.network.protocol.UiTreeData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumentation cannot reliably enable an accessibility service (the system
 * blocks the secure-setting change under test automation), so this test is a
 * manual-run harness. Remove `@Ignore` after enabling Dot in system settings.
 */
@Ignore("需要先手动开启 Dot 无障碍服务，再运行该用例")
@RunWith(AndroidJUnit4::class)
class AccessibilityFlowTest {
    private lateinit var device: UiDevice
    private lateinit var targetContext: Context
    private lateinit var application: DotApplication
    private var scenario: ActivityScenario<DotFixtureActivity>? = null

    @Before
    fun setUp() {
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        application = targetContext.applicationContext as DotApplication
        val component = "${targetContext.packageName}/${DotAccessibilityService::class.java.name}"
        device.executeShellCommand("settings put secure enabled_accessibility_services $component")
        device.executeShellCommand("settings put secure accessibility_enabled 1")
        waitForAccessibilityBinding()
        application.runtime.settings.screenContextEnabled = true
        application.runtime.settings.uiControlEnabled = true
        scenario = ActivityScenario.launch(DotFixtureActivity::class.java)
        device.wait(Until.hasObject(By.text("搜索")), 5_000)
    }

    @After
    fun tearDown() {
        application.runtime.settings.uiControlEnabled = false
        application.runtime.settings.screenContextEnabled = false
        scenario?.close()
        device.executeShellCommand("run-as ${targetContext.packageName} rm -f files/dot_last_tree.json files/dot_last_action.json")
        device.executeShellCommand("settings put secure accessibility_enabled 0")
        device.executeShellCommand("settings put secure enabled_accessibility_services null")
    }

    private fun waitForAccessibilityBinding() {
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            val dump = device.executeShellCommand("dumpsys accessibility")
            if (dump.contains("Bound services:{Service[label=Dot")) return
            Thread.sleep(300)
        }
        error("无障碍服务未绑定")
    }

    @Test
    fun capturesFixtureTreeAndTapsSearchButton() {
        val tree = waitForTree() ?: error("没有采集到 ui_tree")
        val labels = tree.nodes.map { it.text } + tree.nodes.map { it.desc }
        assertTrue(labels.any { it == "搜索" })
        assertTrue(labels.any { it == "测试输入框" })

        val button = tree.nodes.firstOrNull { it.text == "搜索" } ?: error("没有找到搜索按钮")
        val request = ActionRequestData(
            actionId = "test-tap-${System.currentTimeMillis()}",
            action = ActionSpec(
                type = "tap",
                screenId = tree.screenId,
                x = button.center.x,
                y = button.center.y,
                nodeId = button.id,
            ),
        )
        val json = DotProtocol.json.encodeToString(ActionRequestData.serializer(), request)
        val encoded = Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        device.executeShellCommand(
            "am broadcast -a com.dotagent.dot.DEBUG_ACTION --es action_b64 $encoded",
        )
        val result = waitForActionResult() ?: error("没有收到 action_result")
        assertEquals("ok", result.status)
        assertTrue(device.wait(Until.hasObject(By.textStartsWith("结果：")), 3_000))
    }

    private fun waitForTree(): UiTreeData? {
        val deadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < deadline) {
            val raw = device.executeShellCommand(
                "run-as ${targetContext.packageName} cat files/dot_last_tree.json",
            ).trim()
            if (raw.startsWith("{")) {
                runCatching {
                    return DotProtocol.json.decodeFromString(UiTreeData.serializer(), raw)
                }
            }
            Thread.sleep(200)
        }
        return null
    }

    private fun waitForActionResult(): ActionResultData? {
        val deadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < deadline) {
            val raw = device.executeShellCommand(
                "run-as ${targetContext.packageName} cat files/dot_last_action.json",
            ).trim()
            if (raw.startsWith("{")) {
                runCatching {
                    return DotProtocol.json.decodeFromString(ActionResultData.serializer(), raw)
                }
            }
            Thread.sleep(200)
        }
        return null
    }
}
