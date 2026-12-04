package com.moteagent.mote.markdown

import android.content.Context
import android.graphics.Color
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.URLSpan
import android.text.util.Linkify
import android.widget.TextView
import io.noties.markwon.Markwon
import io.noties.markwon.ext.latex.JLatexMathPlugin
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tasklist.TaskListPlugin
import io.noties.markwon.inlineparser.MarkwonInlineParserPlugin
import io.noties.markwon.linkify.LinkifyPlugin
import ru.noties.jlatexmath.JLatexMathAndroid

/**
 * Shared Markwon configuration. One instance is reused by every message view
 * so plugins, caches and LaTeX resources are not rebuilt per message.
 */
class MarkdownRenderer private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val markwon: Markwon

    init {
        val density = appContext.resources.displayMetrics.scaledDensity
        val bodyTextSizePx = 15f * density
        JLatexMathAndroid.init(appContext)
        markwon = Markwon.builder(appContext)
            .usePlugin(MarkwonInlineParserPlugin.create())
            .usePlugin(
                JLatexMathPlugin.create(
                    bodyTextSizePx,
                    object : JLatexMathPlugin.BuilderConfigure {
                        override fun configureBuilder(builder: JLatexMathPlugin.Builder) {
                            builder.inlinesEnabled(true)
                            builder.blocksEnabled(true)
                            builder.theme().textColor(Color.rgb(36, 51, 49))
                            builder.theme().blockFitCanvas(true)
                        }
                    },
                ),
            )
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TaskListPlugin.create(appContext))
            .usePlugin(TablePlugin.create(appContext))
            .usePlugin(LinkifyPlugin.create(Linkify.WEB_URLS))
            .build()
    }

    fun toSpanned(markdown: String): Spanned {
        val normalized = MarkdownNormalizer.normalize(markdown)
        return replaceLinks(markwon.toMarkdown(normalized))
    }

    fun render(view: TextView, markdown: String, textColor: Int = Color.rgb(36, 51, 49)) {
        view.setTextColor(textColor)
        // setParsedMarkdown (not TextView.text) is required so plugin lifecycle
        // hooks run and async LaTeX drawables can attach to this TextView.
        markwon.setParsedMarkdown(view, toSpanned(markdown))
    }

    /** Replace Markwon's URLSpan with a handler that validates the scheme and confirms. */
    private fun replaceLinks(source: Spanned): Spanned {
        val builder = SpannableStringBuilder(source)
        val spans = builder.getSpans(0, builder.length, URLSpan::class.java)
        for (span in spans) {
            val start = builder.getSpanStart(span)
            val end = builder.getSpanEnd(span)
            val flags = builder.getSpanFlags(span)
            builder.removeSpan(span)
            if (start >= 0 && end > start) {
                builder.setSpan(SafeLinkSpan(span.url), start, end, flags)
            }
        }
        return builder
    }

    companion object {
        @Volatile
        private var instance: MarkdownRenderer? = null

        fun get(context: Context): MarkdownRenderer =
            instance ?: synchronized(this) {
                instance ?: MarkdownRenderer(context).also { instance = it }
            }
    }
}
