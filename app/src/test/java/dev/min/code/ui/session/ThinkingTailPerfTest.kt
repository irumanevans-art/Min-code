package dev.min.code.ui.session

import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkingTailPerfTest {
    private fun referenceLastNonBlankLine(text: String): String =
        text.lineSequence().lastOrNull { it.isNotBlank() }?.trim().orEmpty()

    @Test
    fun `lastNonBlankLine matches lineSequence across edge cases and huge inputs`() {
        val cases = listOf(
            "",
            " ",
            "   \n\t\r\n   ",
            "x",
            "  single line  ",
            "first\nsecond",
            "first\n  second  \n\n  \t  ",
            "line1\r\n\tline2\t\r\n\r\n",
            "line1\rline2\r",
            "中文第一行\n  第二行思考……  \n",
            ("a".repeat(120) + "\n").repeat(500) + "  final thought token  \n\n   ",
        )
        cases.forEach { sample ->
            assertEquals(
                "mismatch for len=${sample.length}",
                referenceLastNonBlankLine(sample),
                lastNonBlankLine(sample),
            )
        }
    }
}
