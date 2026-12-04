package com.moteagent.mote.markdown

import android.content.Context
import android.graphics.Color
import android.text.method.LinkMovementMethod
import android.util.AttributeSet
import android.view.View
import android.widget.TextView

/** TextView wired to the shared Markwon renderer. */
class MarkdownTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextView(context, attrs) {
    init {
        setTextColor(Color.rgb(36, 51, 49))
        textSize = 14f
        setLineSpacing(0f, 1.12f)
        setTextIsSelectable(true)
        movementMethod = LinkMovementMethod.getInstance()
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    fun setMarkdown(markdown: String) {
        MarkdownRenderer.get(context).render(this, markdown)
        // Setting text can reset the movement method on some platforms.
        movementMethod = LinkMovementMethod.getInstance()
    }
}
