package com.moteagent.mote.markdown

/** Plain-text fallback for notifications, logs and short summaries. */
object MarkdownPlainText {
    private val fencedCode = Regex("""(?s)```[\s\S]*?```|~~~[\s\S]*?~~~""")
    private val inlineCode = Regex("""`([^`]*)`""")
    private val image = Regex("""!\[([^\]]*)]\([^)]*\)""")
    private val link = Regex("""\[([^\]]*)]\(([^)]*)\)""")
    private val heading = Regex("""(?m)^#{1,6}\s*""")
    private val listMarker = Regex("""(?m)^\s*[-*+]\s+""")
    private val emphasis = Regex("""[*_~]{1,3}""")
    private val mathDelimiter = Regex("""\\\[|\\\]|\\\(|\\\)""")
    private val dollarDelimiter = Regex(Regex.escape("$$") + "|" + Regex.escape("$"))

    fun toPlainText(markdown: String): String {
        var text = markdown
        text = fencedCode.replace(text, " [code] ")
        text = inlineCode.replace(text, "$1")
        text = image.replace(text, "$1")
        text = link.replace(text) { match ->
            val label = match.groupValues[1]
            val url = match.groupValues[2]
            if (label.isBlank()) url else "$label ($url)"
        }
        text = heading.replace(text, "")
        text = listMarker.replace(text, "• ")
        text = emphasis.replace(text, "")
        text = mathDelimiter.replace(text, "")
        text = dollarDelimiter.replace(text, "")
        return text.replace(Regex("""\s+"""), " ").trim()
    }
}
