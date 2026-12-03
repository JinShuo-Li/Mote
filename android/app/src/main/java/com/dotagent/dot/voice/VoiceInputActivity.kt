package com.dotagent.dot.voice

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast
import com.dotagent.dot.dotRuntime
import com.dotagent.dot.network.LinkState

class VoiceInputActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val linkState = dotRuntime.client.status.value.state
        if (linkState != LinkState.READY && linkState != LinkState.CONNECTED) {
            Toast.makeText(this, "请先连接后端，再使用语音发送", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出要发送给 Dot 的指令")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        try {
            startActivityForResult(intent, REQUEST_SPEECH)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "当前系统没有可用的语音识别服务，请使用文本输入", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SPEECH && resultCode == RESULT_OK) {
            val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) {
                if (!dotRuntime.sendMessage(text, inputMode = "voice")) {
                    dotRuntime.state.setVoiceDraft(text)
                    Toast.makeText(this, "连接已断开，转写文本已保留", Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(this, "未识别到文本", Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }

    companion object {
        private const val REQUEST_SPEECH = 73
    }
}
