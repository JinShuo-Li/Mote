package com.moteagent.mote.debug

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Debug-only target for accessibility capture/executor tests. Not shipped in
 * release builds.
 */
class MoteFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val padding = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(padding, padding, padding, padding)
        }
        val title = TextView(this).apply {
            text = "Dot 测试页面"
            textSize = 22f
        }
        val input = EditText(this).apply {
            hint = "输入测试文本"
            contentDescription = "测试输入框"
        }
        val result = TextView(this).apply {
            text = "尚未搜索"
            textSize = 16f
        }
        val search = Button(this).apply {
            text = "搜索"
            contentDescription = "搜索按钮"
            setOnClickListener {
                result.text = "结果：${input.text}"
            }
        }
        val more = Button(this).apply {
            text = "更多"
            setOnClickListener {
                result.text = "更多选项"
            }
        }
        root.addView(title, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(input, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(search, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(more, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(result, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setContentView(root)
    }
}
