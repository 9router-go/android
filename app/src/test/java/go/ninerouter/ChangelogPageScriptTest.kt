package go.ninerouter.app

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Change Log modal's page is HTML this app builds, and the JavaScript
 * inside it is the API the modal drives through `evaluateJavascript`. A
 * syntax error in that script fails nowhere: the WebView drops the whole
 * block, every function the modal calls is undefined, and the modal comes
 * back blank - which reads as a broken markdown renderer rather than a
 * broken page. `setChangelog`'s `try` once lost its closing brace to
 * exactly that failure, and nothing on the device reported it.
 *
 * The page is built here without a WebView, and the engine is a stub: only
 * the page's own code is under test.
 */
class ChangelogPageScriptTest {

    @Test
    fun `every script block in the page parses`() {
        for (isDark in listOf(true, false)) {
            val blocks = ChangelogDialog().changelogPageHtml(isDark, STUB).scriptBlocks()
            assertTrue("the page carries no <script> blocks at all", blocks.isNotEmpty())
            blocks.forEach { block ->
                assertTrue(
                    "unbalanced script - a syntax error the WebView reports nowhere:\n$block",
                    block.balanced(),
                )
            }
        }
    }

    @Test
    fun `the page declares every function the modal calls`() {
        val page = ChangelogDialog().changelogPageHtml(isDark = true, marked = STUB)
        CALLED_FROM_KOTLIN.forEach { name ->
            assertTrue(
                "the page does not declare $name(); evaluateJavascript would call an undefined function",
                Regex("function\\s+$name\\s*\\(").containsMatchIn(page),
            )
        }
    }

    private fun String.scriptBlocks(): List<String> =
        Regex("<script>(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
            .findAll(this)
            .map { it.groupValues[1] }
            .toList()

    /**
     * Whether braces and parentheses balance once comments and string
     * literals are removed.
     *
     * A block that does not balance never compiles, and a dropped block is
     * invisible on the device. shortcut: no JS parser is on this test's
     * classpath, so this is a balance scan and not a grammar; upgrade it to
     * a real parser if one ever becomes a dependency. Regex literals are
     * not scanned: the page has none, and one would need a JavaScript
     * tokenizer to tell a literal from a division.
     */
    private fun String.balanced(): Boolean {
        var curly = 0
        var round = 0
        var i = 0
        while (i < length) {
            val c = this[i]
            val next = getOrNull(i + 1)
            when {
                c == '/' && next == '/' -> {
                    i = lineEndFrom(i)
                    continue
                }
                c == '/' && next == '*' -> {
                    i = blockCommentEndFrom(i)
                    continue
                }
                c == '\'' || c == '"' || c == '`' -> {
                    i = stringEndFrom(i, c)
                    continue
                }
            }
            when (c) {
                '{' -> curly++
                '}' -> curly--
                '(' -> round++
                ')' -> round--
            }
            if (curly < 0 || round < 0) return false
            i++
        }
        return curly == 0 && round == 0
    }

    private fun String.lineEndFrom(start: Int): Int {
        val newline = indexOf('\n', start)
        return if (newline < 0) length else newline + 1
    }

    private fun String.blockCommentEndFrom(start: Int): Int {
        val end = indexOf("*/", start + 2)
        return if (end < 0) length else end + 2
    }

    private fun String.stringEndFrom(start: Int, quote: Char): Int {
        var i = start + 1
        while (i < length) {
            when (this[i]) {
                '\\' -> i += 2
                quote -> return i + 1
                else -> i++
            }
        }
        return length
    }

    private companion object {
        /** The page inlines the real engine; the script under test is its own. */
        const val STUB = "/* engine */"

        /** Every function the dialog evaluates by name. */
        val CALLED_FROM_KOTLIN = listOf(
            "appendChunk", "stageLen", "finishChunks", "setChangelog",
            "searchChangelog", "stepMark", "clearSearch",
        )
    }
}