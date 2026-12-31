package dev.codexui.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import dev.codexui.domain.StreamItem
import dev.codexui.ui.conversation.ReplyBlock
import dev.codexui.ui.conversation.ReplyRenderer
import dev.codexui.ui.conversation.WEB_LINK
import dev.codexui.ui.conversation.isShortPlainReply
import dev.codexui.ui.conversation.parseReply
import dev.codexui.ui.conversation.webLink
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyMarkdownTest {
    private val source = "# Hello 世界\n\n**粗体** *italic* `内联`\n[说明](https://example.org/a)\n\n" +
        "```kt\n  val x = 1\n\n  println(x)\n```"

    @Test fun shortPlainRepliesMatchTheCompleteParserAndRejectAmbiguousInput() {
        for (text in listOf("Preview 123", "row-7...", "测试通过，见 src/main。  ", "中".repeat(512))) {
            assertTrue(text, isShortPlainReply(text))
            assertEquals(listOf(ReplyBlock(AnnotatedString(text))), parseReply(text))
        }
        for (text in listOf("", "a".repeat(513), "1. item", "- item", "# heading", "    code",
            "text\n---", "text\rcontinued", "text\tcode", "A **bold**", "a_b_", "a `b`",
            "a [b](https://example.org)", "a <b>", "a &amp;", "a \\!", "a\u0000b")) {
            assertFalse(text, isShortPlainReply(text))
        }
    }

    @Test fun proseKeepsBreaksAndStylesWithoutExposingFormattingSyntax() {
        val blocks = parseReply(source)
        assertEquals(1, blocks.first().heading)
        assertEquals("Hello 世界", blocks.first().body.text)
        val body = blocks[1].body
        assertEquals("粗体 italic 内联\n说明", body.text)
        assertTrue(body.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertTrue(body.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
        assertTrue(body.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
        val link = body.getStringAnnotations(WEB_LINK, 0, body.length).single()
        assertEquals("https://example.org/a", link.item)
        assertEquals("说明", body.text.substring(link.start, link.end))
        assertEquals("plain  ", parseReply("plain  ").single().body.text)
    }

    @Test fun quoteAndNestedListsPreserveOrderAndIndentation() {
        val blocks = parseReply("> quote\n\n3. third\n   - nested\n4. fourth")
        assertTrue(blocks.first().quote)
        assertEquals(listOf("", "3.", "•", "4."), blocks.map { it.marker })
        assertEquals(listOf(0, 1, 2, 1), blocks.map { it.indent })
    }

    @Test fun tablesKeepColumnAlignmentEscapedPipesStylesAndLinkPolicy() {
        val table = parseReply("| 方案 | 耗时 | 详情 |\n| :--- | ---: | :---: |\n" +
            "| **A\\|B** | `3 ms` | [查看](https://example.org) |\n" +
            "| C | [本机](file:///tmp) |").single().table
        assertEquals(listOf(3, 3, 3), table.map { it.size })
        assertEquals(listOf(TextAlign.Left, TextAlign.Right, TextAlign.Center), table.first().map { it.alignment })
        assertEquals("A|B", table[1][0].text.text)
        assertEquals(FontWeight.Bold, table[1][0].text.spanStyles.single().item.fontWeight)
        assertEquals(FontFamily.Monospace, table[1][1].text.spanStyles.single().item.fontFamily)
        fun links(row: Int, col: Int) = table[row][col].text.let { it.getStringAnnotations(WEB_LINK, 0, it.length) }
        assertEquals("https://example.org/", links(1, 2).single().item)
        assertTrue(links(2, 1).isEmpty())
        assertEquals("", table[2][2].text.text)
    }

    @Test fun tableWithTooManyCellsFallsBackWithoutLosingTheLastLine() {
        val text = "x | y\n--- | ---\n" + "a | b\n".repeat(128) + "\n**末行**"
        assertEquals(text, parseReply(text).single().body.text)
    }

    @Test fun onlyUnambiguousWebDestinationsCanBeOfferedForConfirmation() {
        assertEquals("https://example.org/", webLink("HTTPS://EXAMPLE.ORG"))
        assertEquals("http://localhost:8787/p?q=2", webLink("http://localhost:8787/p?q=2"))
        listOf("/tmp/a", "//somewhere", "file:///a", "intent://activity", "javascript:alert(1)",
            "https:example.org", "https:///evil", "https://a@b", "http://a:65536", "https://host:",
            "https://host\\@foo", "https://a/\n", "data:text/plain,Hello").forEach { assertNull(it, webLink(it)) }
        val body = parseReply("[文件](/tmp/a) [other](custom:open) ![alt](https://example.org/img) <b>x</b>")
            .single().body
        assertEquals("文件 (/tmp/a) other (custom:open) alt <b>x</b>", body.text)
        assertTrue(body.getStringAnnotations(WEB_LINK, 0, body.length).isEmpty())
        assertEquals("<div>literal</div>", parseReply("<div>literal</div>").single().body.text)
    }

    @Test fun copyUsesUnmodifiedSourceOrOnlyLiteralCodeIncludingWhitespace() {
        val item = StreamItem("id", "agentMessage", source)
        val code = parseReply(item.text).last()
        assertEquals("kt", code.language)
        assertEquals("  val x = 1\n\n  println(x)\n", code.body.text)
        assertEquals(source, item.text)
        assertEquals("  partial", parseReply("```js\n  partial").single().body.text)
    }

    @Test fun excessiveDepthLengthAndBlockCountsReturnTheEntireOriginal() {
        for (input in listOf("> ".repeat(40) + "**nested**", "x".repeat(65_537) + "*end*",
            "# heading\n\n".repeat(300))
        ) {
            val block = parseReply(input).single()
            assertEquals(input, block.body.text)
            assertTrue(block.body.spanStyles.isEmpty())
        }
    }

    @Test fun splitsInsideEmphasisUrlAndFenceEndLikeOneShotParsing() = runBlocking {
        val expected = parseReply(source)
        for (token in listOf("粗", "https://exa", "``", "  val x")) {
            val prefix = source.take(source.indexOf(token) + token.length)
            val renderer = ReplyRenderer()
            val seen = mutableListOf<List<ReplyBlock>>()
            renderer.render("key", flowOf(prefix), false, { prefix }) { seen.add(it) }
            assertTrue(seen.single().any { it.body.text.isNotBlank() })
            renderer.render("key", flowOf(source), true, { source }) { seen.add(it) }
            assertEquals(expected, seen.last())
        }
    }

    @Test fun correctedOrInterruptedReplyWinsAndUnchangedTextIsNotReparsed() = runBlocking {
        var parses = 0
        val renderer = ReplyRenderer { parses++; parseReply(it) }
        val seen = mutableListOf<List<ReplyBlock>>()
        renderer.render("key", flowOf("old"), false, { source }) { error("stale result") }
        renderer.render("key", flowOf(source), true, { source }) { seen.add(it) }
        val partial = "```kt\n    stopped"
        renderer.render("key", flowOf(partial), false, { partial }) { seen.add(it) }
        renderer.render("key", flowOf(partial), true, { partial }) { seen.add(it) }
        assertEquals(parseReply(source), seen.first())
        assertSame(seen[1], seen[2])
        assertEquals("    stopped", seen.last().single().body.text)
        assertEquals(3, parses)
    }

    @Test fun separateConversationsAndTurnsDoNotShareResultsForTheSameId() = runBlocking {
        val first = ReplyRenderer()
        val second = ReplyRenderer()
        val key = StreamItem.keyFor("t", "same")
        first.render(key, flowOf(source), true, { source }) {}
        assertNull(second.cached(key, source))
        assertNull(first.cached(StreamItem.keyFor("another", "same"), source))
        assertNull(first.cached(key, "edited"))
        assertEquals(parseReply(source), first.cached(key, source))
    }

    @Test fun appendReusesStableBlocksAndChecksEvenAnUnchangedTerminalSource() = runBlocking {
        var parses = 0
        val renderer = ReplyRenderer { parses++; parseReply(it) }
        for ((id, initial, suffix) in listOf(
            Triple("code", "# title\n\n```kt\n" + "println(0)\n".repeat(500), "println(1)\n"),
            Triple("plain", "# title\n\n正文", "追加"),
        )) {
            val before = parses
            renderer.render(id, flowOf(initial), false, { initial }) {}
            val first = renderer.cached(id, initial)!!.first()
            val next = initial + suffix
            renderer.render(id, flowOf(next), false, { next }) { blocks ->
                assertSame(first, blocks.first())
                assertEquals(parseReply(next), blocks)
            }
            assertEquals(before + 1, parses)
            renderer.render(id, flowOf(next), true, { next }) { assertEquals(parseReply(next), it) }
            assertEquals(before + 2, parses)
        }
    }

    @Test fun splitTerminatorsReferencesAndLimitAlwaysMatchFullDocument() = runBlocking {
        val renderer = ReplyRenderer()
        for (parts in listOf(
            listOf("```kt\nabc", "\n``", "`\n", "after"),
            listOf("[name][id]\n\nplain", "text", "\n\n[id]: https://example.org"),
            listOf("名称 | 状态", "\n--- | ---\n", "A | **通过", "**\n"),
            listOf("  ~~~\n  indented\n", "  next\n", "  ~~~"),
            listOf("```kt\n", "x".repeat(65_536)),
        )) {
            var text = ""
            for (part in parts) {
                text += part
                renderer.render("a", flowOf(text), false, { text }) { assertEquals(parseReply(text), it) }
            }
        }
    }
}
