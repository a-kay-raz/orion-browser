package app.ember.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {

    @Test fun rendersCoreMarkdownAndTables() {
        val md = """
            # Title
            Hello **world** and `code`

            - [x] Done
            - [ ] Todo

            | A | B |
            | --- | --- |
            | 1 | 2 |

            ```kotlin
            val x = 1 < 2
            ```
        """.trimIndent()
        val html = Markdown.toHtmlBody(md)
        assertTrue(html.contains("<h1>Title</h1>"))
        assertTrue(html.contains("<strong>world</strong>"))
        assertTrue(html.contains("<code>code</code>"))
        assertTrue(html.contains("chk on"))
        assertTrue(html.contains("<th>A</th><th>B</th>"))
        assertTrue(html.contains("<td>1</td><td>2</td>"))
        assertTrue(html.contains("val x = 1 &lt; 2"))
    }

    @Test fun blocksUnsafeLinksAndEscapesRawHtml() {
        val html = Markdown.toHtmlBody("<script>alert(1)</script> [click](javascript:alert(1)) [ok](https://example.com)")
        assertFalse(html.contains("<script>"))
        assertTrue(html.contains("&lt;script&gt;"))
        assertFalse(html.contains("javascript:"))
        assertTrue(html.contains("href=\"https://example.com\""))
    }

    @Test fun detectsMarkdownNamesAndMimes() {
        assertTrue(Markdown.isMarkdownName("README.md"))
        assertTrue(Markdown.isMarkdownName("notes.MARKDOWN"))
        assertFalse(Markdown.isMarkdownName("report.pdf"))
        assertTrue(Markdown.isMarkdownMime("text/markdown; charset=utf-8"))
        assertTrue(Markdown.isMarkdownMime("text/x-markdown"))
        assertFalse(Markdown.isMarkdownMime("text/plain"))
    }

    @Test fun documentIncludesStrictCspAndRestrictsImagesToHttp() {
        val doc = Markdown.toDocument(
            title = "Test",
            source = "![bad](mailto:a@b.com) ![frag](#x) ![ok](https://example.com/a.png)",
            bgColor = 0xFF000000.toInt(),
            inkColor = 0xFFFFFFFF.toInt(),
            softColor = 0xFFAAAAAA.toInt(),
            raisedColor = 0xFF222222.toInt(),
            accentColor = 0xFF4F8EF7.toInt(),
        )
        assertTrue(doc.contains("http-equiv=\"Content-Security-Policy\""))
        assertTrue(doc.contains("default-src 'none'"))
        assertFalse(doc.contains("src=\"mailto:"))
        assertFalse(doc.contains("src=\"#x\""))
        assertTrue(doc.contains("src=\"https://example.com/a.png\""))
    }

    @Test fun emphasisDoesNotCorruptUrlsOrLinkLabels() {
        val html = Markdown.toHtmlBody("[**bold**](https://example.com/a_b_c/d_e) ![alt_text](https://example.com/x_y_z.png)")
        assertTrue(html.contains("<a href=\"https://example.com/a_b_c/d_e\"><strong>bold</strong></a>"))
        assertTrue(html.contains("<img alt=\"alt_text\" src=\"https://example.com/x_y_z.png\">"))
    }
}
