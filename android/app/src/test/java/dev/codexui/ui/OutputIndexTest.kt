package dev.codexui.ui

import dev.codexui.domain.MAX_TOOL_OUTPUT
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.withItem
import dev.codexui.domain.withToolOutput
import dev.codexui.ui.conversation.ChatEntry
import dev.codexui.ui.conversation.ChatLayout
import dev.codexui.ui.conversation.ConversationRowKeys
import dev.codexui.ui.conversation.OutputIndex
import dev.codexui.ui.conversation.VisibleOutputs
import dev.codexui.ui.conversation.conversationRows
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class OutputIndexTest {
    // Independent flat reference: the pre-1.1.17 full rescan, without prefix reuse.
    private fun reference(text: String): List<IntRange> = buildList {
        var start = 0
        while (start < text.length) {
            var end = start
            var lines = 0
            while (end < text.length && end - start < 384 && lines < 8) {
                if (text[end++] == '\n') lines++
            }
            if (end < text.length && (text[end - 1].isHighSurrogate() ||
                    (text[end - 1] == '\r' && text[end] == '\n'))) end--
            add(start until end)
            start = end
        }
    }

    @Test fun replyStatusAndClosedLogUpdatesSkipAllThirtyOpenLogs() {
        val reply = StreamItem("reply", "agentMessage", "ready", "t")
        val tools = (1..31).map {
            StreamItem("log$it", "commandExecution", turnId = "t", output = "x".repeat(18_700))
        }
        var items = emptyMap<String, StreamItem>().withItem(reply)
        for (tool in tools) items = items.withItem(tool)
        val rows = conversationRows(items.values).map(::ConversationRowKeys)
        val layout = ChatLayout(rows, mapOf(tools.first().key to true))
        val open = tools.take(30).mapTo(mutableSetOf()) { it.key }
        val index = OutputIndex()
        val visited = mutableListOf<String>()
        val outputs = VisibleOutputs(layout, open) { id, log ->
            visited.add(id)
            index.ranges(id, log)
        }
        val before = outputs.resolve(items)
        assertEquals(30, visited.size)
        visited.clear()
        val hidden = tools.last().key
        val active = tools.first().key
        repeat(600) { tick ->
            val body = items.getValue(reply.key)
            items = when (tick % 3) {
                0 -> items.withItem(body.copy(body = body.body.append(".")))
                1 -> items.withItem(items.getValue(active).copy(status = "status$tick"))
                else -> items.withItem(items.getValue(hidden).withToolOutput(".", append = true))
            }
            assertSame(before, outputs.resolve(items))
        }
        assertEquals(emptyList<String>(), visited)
        // A later reply in the same frame must not hide the one log update.
        items = items.withItem(items.getValue(active).withToolOutput("\n".repeat(16), append = true))
            .withItem(reply.copy(body = StreamText.of("final")))
        val after = outputs.resolve(items)
        assertEquals(listOf(active), visited)
        assertNotSame(before, after)
        assertEquals(reference(tools.first().output), before.getValue(active))
        assertEquals(reference(tools.first().output + "\n".repeat(16)), after.getValue(active))
        for (id in open - active) assertSame(before[id], after[id])
        assertFalse(items.getValue(active).log.isMaterialized)
        assertFalse(items.getValue(hidden).log.isMaterialized)
    }

    @Test fun skippedUpdatesBranchesAndRestoresReconcileEveryLog() {
        val a = StreamItem("Aa", "commandExecution", turnId = "t", output = "x".repeat(800))
        val b = a.copy(id = "BB")
        val base = emptyMap<String, StreamItem>().withItem(a).withItem(b)
        val rows = conversationRows(base.values).map(::ConversationRowKeys)
        val layout = ChatLayout(rows, mapOf(a.key to true))
        val index = OutputIndex()
        val visible = VisibleOutputs(layout, base.keys, index::ranges)
        fun check(items: Map<String, StreamItem>) {
            val expected = items.mapValues { reference(it.value.output) }
            val actual = visible.resolve(items)
            assertEquals(expected, actual)
            assertEquals(layout.entries(expected).map { it.key }, layout.entries(actual).map { it.key })
        }
        check(base)
        val left = base.withItem(a.withToolOutput("\n".repeat(800)))
        val right = base.withItem(b.withToolOutput("b".repeat(400)))
        check(left)
        check(right)
        check(right.withItem(a.withToolOutput("a")).withItem(b.withToolOutput("\n".repeat(24))))
        check(base)
        check(mapOf(b.key to b.withToolOutput("short")))
        check(left)
        check(left.withItem(a.withToolOutput("y".repeat(800))))
    }

    @Test fun switchingAndFoldingDropsOldSplitsAndReopensTheLatestText() {
        val a = StreamItem("cmd", "commandExecution", turnId = "t1", output = "x".repeat(800))
        val b = a.copy(turnId = "t2")
        val items = emptyMap<String, StreamItem>().withItem(a).withItem(b)
        val rows = conversationRows(items.values).map(::ConversationRowKeys)
        val index = OutputIndex()
        fun visible(vararg expanded: String): VisibleOutputs {
            val layout = ChatLayout(rows, expanded.associateWith { true })
            return VisibleOutputs(layout, items.keys, index::ranges)
        }
        val first = visible(a.key)
        val old = first.resolve(items).getValue(a.key)
        index.retain(first.ids)
        val switched = visible(b.key)
        assertEquals(setOf(b.key), switched.resolve(items).keys)
        index.retain(switched.ids)
        // A click that precomputes a split can be superseded before layout.
        val prepared = index.ranges(a.key, a.log)
        assertNotSame(old, prepared)
        index.retain(switched.ids)
        assertNotSame(prepared, index.ranges(a.key, a.log))
        val hidden = visible()
        val changed = items.withItem(a.withToolOutput("\n".repeat(800)))
        assertEquals(0, hidden.resolve(changed).size)
        index.retain(hidden.ids)
        val reopened = visible(a.key, b.key).resolve(changed)
        assertEquals(reference("\n".repeat(800)), reopened.getValue(a.key))
        assertEquals(reference(b.output), reopened.getValue(b.key))
        assertEquals(reference(a.output), old)
    }

    @Test fun thirtyOpenLogsStayChunkedForSixHundredUpdatesAndVisibleReads() {
        val log = "0123456789abcdef ".repeat(1100)
        val history = (1..1000).map { StreamItem("a", "agentMessage", "reply", "t$it") }
        val tools = (1..30).map { StreamItem("log$it", "commandExecution", turnId = "t1000", output = log) }
        val items = (history + tools).associateByTo(linkedMapOf()) { it.key }
        val legacy = tools.associateByTo(linkedMapOf()) { it.key }
        val rows = conversationRows(items.values).asReversed().map(::ConversationRowKeys)
        val layout = ChatLayout(rows, mapOf(tools.first().key to true))
        val open = tools.mapTo(linkedSetOf()) { it.key }
        val outputs = VisibleOutputs(layout, open, OutputIndex()::ranges)
        val initial = outputs.resolve(items)
        var previous = initial
        var legacyUnits = 0
        var materialized = 0
        repeat(20) { tick ->
            for (key in open) {
                val next = items.getValue(key).withToolOutput(".", append = true)
                assertFalse(next.log.isMaterialized)
                items[key] = next
            }
            val ranges = outputs.resolve(items)
            val expected = log + ".".repeat(tick + 1)
            val blocks = reference(expected)
            val entries = layout.entries(ranges)
            assertEquals(1000 + 1 + 30 + blocks.size * 30, entries.size)
            for (key in open) {
                val actual = ranges.getValue(key)
                assertEquals(blocks, actual)
                assertSame(previous.getValue(key).first(), actual.first())
                // Replay the old index's full output read on a separate snapshot.
                val old = legacy.getValue(key).withToolOutput(".", append = true)
                legacy[key] = old
                assertFalse(old.log.isMaterialized)
                val output = old.output
                assertEquals(expected, output)
                legacyUnits += output.length
            }
            val visible = entries.first() as ChatEntry.Output
            assertEquals(tools.last().key, visible.id)
            assertEquals(expected.substring(blocks.last()), items.getValue(visible.id).log.substring(visible.range))
            materialized += open.count { items.getValue(it).log.isMaterialized }
            previous = ranges
        }
        assertEquals(11_226_300, legacyUnits)
        assertEquals(0, materialized)
        assertEquals(reference(log), initial.getValue(tools.first().key))
        for (key in open) assertEquals(log + ".".repeat(20), items.getValue(key).output)
    }

    @Test fun rollingAndReplacedLogsMatchFlatRangesAndReassembleWithoutFlattening() {
        val random = Random(25)
        val index = OutputIndex()
        var text = StreamText.of("")
        var flat = ""
        fun update(delta: String, replace: Boolean = false) {
            if (replace) {
                text = StreamText.of("")
                flat = ""
            }
            text = text.append(delta, MAX_TOOL_OUTPUT)
            val full = flat + delta
            var cut = (full.length - MAX_TOOL_OUTPUT).coerceAtLeast(0)
            if (cut > 0 && full[cut].isLowSurrogate() && full[cut - 1].isHighSurrogate()) cut++
            flat = full.substring(cut)
            val cached = text.isMaterialized
            val ranges = index.ranges("log", text)
            assertEquals(reference(flat), ranges)
            assertEquals(flat, ranges.joinToString("") { text.substring(it) })
            assertEquals(cached, text.isMaterialized)
        }
        update("\n".repeat(MAX_TOOL_OUTPUT))
        update("short", replace = true)
        update("", replace = true)
        update("x".repeat(383) + "\r")
        update("\n".repeat(8) + "x".repeat(374) + "\uD83D")
        update("\uDE00")
        update("😀" + "x".repeat(MAX_TOOL_OUTPUT - 2), replace = true)
        update("\n")
        update("x".repeat(MAX_TOOL_OUTPUT), replace = true)
        update("y".repeat(MAX_TOOL_OUTPUT), replace = true)
        repeat(250) {
            val part = listOf("字", "x", "😀", "\n", "\r\n", "abc", "\r").random(random)
            update(part.repeat(random.nextInt(1, 350)), replace = it % 83 == 82)
        }
    }
}
