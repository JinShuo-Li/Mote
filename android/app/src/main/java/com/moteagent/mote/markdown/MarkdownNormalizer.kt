package com.moteagent.mote.markdown

/**
 * Normalizes model-produced Markdown before it reaches Markwon.
 *
 * Markwon's LaTeX plugin only understands `$$...$$` (block when the opening
 * `$$` is alone on a line, inline otherwise). Models commonly emit `$...$`,
 * `\(...\)` and `\[...\]`, so this class converts those forms while leaving
 * fenced/inline code untouched.
 */
object MarkdownNormalizer {
    private val fencedCode = Regex(
        """(?s)(```[\s\S]*?```|~~~[\s\S]*?~~~)""",
    )
    private val inlineCode = Regex("""(`+)([\s\S]*?)\1""")

    fun normalize(source: String): String {
        if (source.isBlank()) return source

        val protected = ArrayList<String>()
        var text = protect(source, fencedCode, protected)
        text = protect(text, inlineCode, protected)
        // Remote images are not loaded; keep the alt text only.
        text = Regex("""!\[([^\]]*)]\([^)]*\)""").replace(text, "$1")

        // Display math written as \[...\] or a single-line $$...$$.
        text = Regex("""\\\[(.+?)\\\]""", RegexOption.DOT_MATCHES_ALL).replace(text) { match ->
            "\n$$\n${match.groupValues[1].trim()}\n$$\n"
        }
        text = Regex("""(?m)^[ \t]*\$\$(.+?)\$\$[ \t]*$""").replace(text) { match ->
            "$$\n${match.groupValues[1].trim()}\n$$"
        }

        // Inline math written as \(...\) or $...$.
        text = Regex("""\\\((.+?)\\\)""", RegexOption.DOT_MATCHES_ALL).replace(text) { match ->
            "$$" + match.groupValues[1].trim() + "$$"
        }
        text = Regex("""(?<!\\)\$(?![\s$])([^$\n]+?)(?<![\s\\])\$(?!\$)""").replace(text) { match ->
            val body = match.groupValues[1].trim()
            if (body.isEmpty() || isCurrencyLike(body)) {
                match.value
            } else {
                "$$" + body + "$$"
            }
        }

        return restore(text, protected)
    }

    private fun protect(
        source: String,
        pattern: Regex,
        store: MutableList<String>,
    ): String = pattern.replace(source) { match ->
        val token = "\u0001${store.size}\u0001"
        store.add(match.value)
        token
    }

    private fun restore(source: String, store: List<String>): String {
        var text = source
        store.forEachIndexed { index, value ->
            text = text.replace("\u0001$index\u0001", value)
        }
        return text
    }

    /** Treat plain numbers as currency (`$5`, `$1,200.00`) instead of math. */
    private fun isCurrencyLike(body: String): Boolean =
        body.matches(Regex("""[\d,.\s]+""")) && body.any { it.isDigit() }
}
