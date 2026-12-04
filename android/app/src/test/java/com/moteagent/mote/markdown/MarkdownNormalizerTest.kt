package com.moteagent.mote.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownNormalizerTest {
    @Test
    fun convertsInlineDollarMath() {
        assertEquals("质能方程 \$\$E=mc^2\$\$ 成立", MarkdownNormalizer.normalize("质能方程 \$E=mc^2\$ 成立"))
    }

    @Test
    fun keepsDisplayMathAsBlock() {
        val source = "\$\$\nE=mc^2\n\$\$"
        assertEquals(source, MarkdownNormalizer.normalize(source))
    }

    @Test
    fun convertsSingleLineDisplayMath() {
        assertEquals("\$\$\nx^2\n\$\$", MarkdownNormalizer.normalize("\$\$x^2\$\$"))
    }

    @Test
    fun convertsLatexParenDelimiters() {
        assertEquals("结果 \$\$a+b\$\$", MarkdownNormalizer.normalize("结果 \\(a+b\\)"))
    }

    @Test
    fun convertsLatexBracketDelimiters() {
        assertEquals("\n\$\$\na+b\n\$\$\n", MarkdownNormalizer.normalize("\\[a+b\\]"))
    }

    @Test
    fun doesNotTouchFencedCode() {
        val source = "```kotlin\nval price = \"\$5\"\nval formula = \"\$x\$\"\n```"
        assertEquals(source, MarkdownNormalizer.normalize(source))
    }

    @Test
    fun doesNotTouchInlineCode() {
        val source = "价格是 `\$5`，公式是 `\$x\$`"
        assertEquals(source, MarkdownNormalizer.normalize(source))
    }

    @Test
    fun treatsCurrencyAsText() {
        assertEquals("价格 \$5 和 \$1,200.00", MarkdownNormalizer.normalize("价格 \$5 和 \$1,200.00"))
    }

    @Test
    fun leavesEscapedDollarAlone() {
        assertEquals("价格 \\\$5", MarkdownNormalizer.normalize("价格 \\\$5"))
    }

    @Test
    fun plainTextStripsMarkdownAndMathDelimiters() {
        val plain = MarkdownPlainText.toPlainText("# 标题\n\n**粗体** 与 \$x^2\$ [链接](https://example.com)")
        assertTrue(plain.contains("标题"))
        assertTrue(plain.contains("粗体"))
        assertTrue(plain.contains("https://example.com"))
        assertTrue(!plain.contains("**"))
    }
}
