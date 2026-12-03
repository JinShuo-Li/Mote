package com.dotagent.dot.markdown

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.view.View
import android.view.WindowManager
import android.widget.Toast

/** Only http/https links are actionable; everything else is shown but ignored. */
class SafeLinkSpan(private val url: String) : ClickableSpan() {
    override fun onClick(widget: View) {
        MarkdownLinkHandler.open(widget.context, url)
    }

    override fun updateDrawState(ds: TextPaint) {
        super.updateDrawState(ds)
        ds.color = Color.rgb(45, 95, 115)
        ds.isUnderlineText = true
    }
}

object MarkdownLinkHandler {
    fun open(context: Context, rawUrl: String) {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (uri == null || (scheme != "http" && scheme != "https")) {
            Toast.makeText(context, "只允许打开 http/https 链接", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("打开链接")
            .setMessage(rawUrl)
            .setPositiveButton("打开") { _, _ ->
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, "没有可打开该链接的应用", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .create()

        // The overlay panel uses the service context, so its dialog must be an
        // application overlay window rather than an activity window.
        if (context !is Activity && Settings.canDrawOverlays(context)) {
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }
        dialog.show()
    }
}
