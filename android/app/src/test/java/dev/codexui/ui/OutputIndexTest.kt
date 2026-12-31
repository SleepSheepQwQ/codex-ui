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
import dev.codexui.ui.conversation.ToggleAnchor
import dev.codexui.ui.conversation.VisibleOutputs
import dev.codexui.ui.conversation.conversationRows
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        assertEquals(reference(tools.first().output), before.ranges.getValue(active))
        assertEquals(reference(tools.first().output + "\n".repeat(16)), after.ranges.getValue(active))
        for (id in open - active) assertSame(before.ranges[id], after.ranges[id])
        assertFalse(items.getValue(active).log.isMaterialized)
        assertFalse(items.getValue(hidden).log.isMaterialized)
    }

    @Test fun burstsVisitOneLogAndRebuildPositionsOnlyWhenItsBlockCountChanges() {
        val log = "x".repeat(18_700)
        val tools = (1..31).map { StreamItem("log$it", "commandExecution", turnId = "t", output = log) }
        var items = emptyMap<String, StreamItem>()
        for (tool in tools) items = items.withItem(tool)
        val layout = ChatLayout(conversationRows(items.values).map(::ConversationRowKeys),
            mapOf(tools.first().key to true))
        val open = tools.take(30).mapTo(mutableSetOf()) { it.key }
        val visited = mutableListOf<String>()
        val index = OutputIndex()
        val visible = VisibleOutputs(layout, open) { id, text ->
            visited.add(id)
            index.ranges(id, text)
        }
        val before = visible.resolve(items)
        var previous = before
        val active = tools[29].key
        val hidden = tools.last().key
        fun append(id: String) {
            items = items.withItem(items.getValue(id).withToolOutput(".", append = true))
        }
        visited.clear()
        var rebuilds = 0
        repeat(75) { batch ->
            repeat(8) { append(active) }
            val current = visible.resolve(items)
            if (previous.positions !== current.positions) rebuilds++
            previous = current
            val expected = reference(log + ".".repeat(8 * (batch + 1)))
            val entries = current.entries
            assertEquals(expected, current.ranges.getValue(active))
            // Reversed: the last tool still has a button, just no output blocks.
            assertEquals("tool:$hidden", entries.first().key)
            val tail = entries[1] as ChatEntry.Output
            assertEquals(active, tail.id)
            assertEquals(expected.last(), tail.range)
            assertEquals("tool:$active", entries[1 + expected.size].key)
            assertFalse(items.getValue(active).log.isMaterialized)
        }
        assertEquals(List(75) { active }, visited)
        assertEquals(2, rebuilds)
        assertEquals(reference(log).last(), (before.entries[1] as ChatEntry.Output).range)
        repeat(600) { append(hidden) }
        assertSame(previous, visible.resolve(items))
        assertEquals(75, visited.size)
        assertEquals(log + ".".repeat(600), items.getValue(active).output)
    }

    @Test fun alternatingLogsVisitEachChangedOpenOutputOncePerRead() {
        val log = "x".repeat(18_700)
        val tools = (1..32).map { StreamItem("log$it", "commandExecution", turnId = "t", output = log) }
        var items = emptyMap<String, StreamItem>()
        for (tool in tools) items = items.withItem(tool)
        val layout = ChatLayout(conversationRows(items.values).map(::ConversationRowKeys),
            mapOf(tools.first().key to true))
        val open = tools.take(30).mapTo(mutableSetOf()) { it.key }
        val index = OutputIndex()
        val visited = mutableListOf<String>()
        val visible = VisibleOutputs(layout, open) { id, text ->
            visited.add(id)
            index.ranges(id, text)
        }
        // A plain map deliberately bypasses revision tracking, reproducing
        // the full lookup path used for interleaved writes in 1.1.19.
        val fullIndex = OutputIndex()
        var fullVisits = 0
        val full = VisibleOutputs(layout, open) { id, text ->
            fullVisits++
            fullIndex.ranges(id, text)
        }
        fun readBatch(): VisibleOutputs.Snapshot {
            val actual = visible.resolve(items)
            val expected = full.resolve(items.toMap())
            assertEquals(expected.ranges, actual.ranges)
            assertEquals(expected.entries.size, actual.entries.size)
            return actual
        }
        val initial = readBatch()
        fullVisits = 0
        val a = tools[0].key
        val b = tools[29].key
        val closed = tools[30].key
        val other = tools[31].key
        fun append(id: String) {
            items = items.withItem(items.getValue(id).withToolOutput(".", append = true))
        }
        visited.clear()
        repeat(75) { batch ->
            repeat(4) { append(a); append(b) }
            val snapshot = readBatch()
            val expected = reference(log + ".".repeat((batch + 1) * 4))
            assertEquals(expected, snapshot.ranges[a])
            assertEquals(expected, snapshot.ranges[b])
            assertSame(initial.ranges[tools[1].key], snapshot.ranges[tools[1].key])
            assertFalse(items.getValue(a).log.isMaterialized)
            assertFalse(items.getValue(b).log.isMaterialized)
        }
        assertEquals(2_250, fullVisits)
        assertEquals(mapOf(a to 75, b to 75), visited.groupingBy { it }.eachCount())
        val last = visible.resolve(items)
        visited.clear()
        fullVisits = 0
        repeat(75) {
            repeat(4) { append(closed); append(other) }
            assertSame(last, readBatch())
        }
        assertEquals(2_250, fullVisits)
        assertEquals(emptyList<String>(), visited)
        repeat(2) { append(a); append(closed); append(b); append(other) }
        val mixed = readBatch()
        assertEquals(setOf(a, b), visited.toSet())
        assertEquals(2, visited.size)
        assertEquals(reference(log + ".".repeat(302)), mixed.ranges[a])
        assertEquals(reference(log), initial.ranges[b])
        assertEquals(log + ".".repeat(302), items.getValue(b).output)
    }

    @Test fun readInsideAnOlderRunAndMissingHistoryBothKeepAllCorrections() {
        val tools = listOf("Aa", "BB", "third", "fourth").map {
            StreamItem(it, "commandExecution", turnId = "t", output = "base")
        }
        var items = emptyMap<String, StreamItem>()
        for (tool in tools) items = items.withItem(tool)
        val layout = ChatLayout(conversationRows(items.values).map(::ConversationRowKeys),
            mapOf(tools.first().key to true))
        val index = OutputIndex()
        val visited = mutableListOf<String>()
        val visible = VisibleOutputs(layout, items.keys) { id, text ->
            visited.add(id)
            index.ranges(id, text)
        }
        fun append(tool: StreamItem) {
            items = items.withItem(items.getValue(tool.key).withToolOutput("\n", append = true))
        }
        val (a, b, c, d) = tools
        append(c)
        val middle = items
        val first = visible.resolve(middle)
        visited.clear()
        repeat(600) { append(c) }
        repeat(16) { append(if (it % 2 == 0) a else b) }
        val crossed = visible.resolve(items)
        assertEquals(mapOf(a.key to 1, b.key to 1, c.key to 1), visited.groupingBy { it }.eachCount())
        assertEquals(items.mapValues { reference(it.value.output) }, crossed.ranges)
        assertEquals(listOf(0..4), first.ranges[c.key])

        // Drop an actual edit from the bounded history. A partial set of
        // recent keys would silently keep the old range for D.
        visited.clear()
        append(d)
        repeat(64) { append(if (it % 2 == 0) a else b) }
        val latest = visible.resolve(items)
        assertEquals(items.keys, visited.toSet())
        assertEquals(items.mapValues { reference(it.value.output) }, latest.ranges)
        assertEquals(listOf(0..3), crossed.ranges[d.key])
        assertEquals(listOf(0..4), latest.ranges[d.key])
        assertEquals(first.ranges, visible.resolve(middle).ranges)
        assertEquals(latest.ranges, visible.resolve(items).ranges)
    }

    @Test fun correctedBoundariesReusePositionsButOppositeResizesMoveTheToolAnchor() {
        val a = StreamItem("a", "commandExecution", turnId = "t", output = "short")
        val b = a.copy(id = "b").withToolOutput("x".repeat(390))
        val items = emptyMap<String, StreamItem>().withItem(a).withItem(b)
        val layout = ChatLayout(conversationRows(items.values).map(::ConversationRowKeys), mapOf(a.key to true))
        val visible = VisibleOutputs(layout, items.keys, OutputIndex()::ranges)
        val initial = visible.resolve(items)
        val correction = "\n".repeat(8) + "y".repeat(382)
        val corrected = items.withItem(b.withToolOutput("partial")).withItem(b.withToolOutput(correction))
        val sameCount = visible.resolve(corrected)
        assertSame(initial.positions, sameCount.positions)
        assertEquals(384..389, (initial.entries.first() as ChatEntry.Output).range)
        assertEquals(8..389, (sameCount.entries.first() as ChatEntry.Output).range)
        val button = "tool:${b.key}"
        assertEquals(button, sameCount.entries[2].key)
        val anchor = ToggleAnchor(button, 2, 1)

        // The new layout has just as many rows, but B lost the block A gained.
        val moved = visible.resolve(corrected.withItem(a.withToolOutput(correction)).withItem(b.withToolOutput("ok")))
        assertEquals(sameCount.entries.size, moved.entries.size)
        assertNotSame(sameCount.positions, moved.positions)
        assertEquals(listOf("output:0:${b.key}", button, "output:8:${a.key}", "output:0:${a.key}",
            "tool:${a.key}", "strip:${a.key}"), moved.entries.map { it.key })
        assertEquals(0, anchor.resolve(moved, 0))
        assertEquals(1, anchor.resolve(sameCount, 0))
        assertEquals(8..389, (sameCount.entries.first() as ChatEntry.Output).range)
    }

    @Test fun siblingBurstsShareAnOriginButOnlyTheSameKeyCanSkipOtherLogs() {
        val a = StreamItem("Aa", "commandExecution", turnId = "t", output = "a")
        val b = a.copy(id = "BB")
        val c = a.copy(id = "c")
        val base = emptyMap<String, StreamItem>().withItem(a).withItem(b).withItem(c)
        val layout = ChatLayout(conversationRows(base.values).map(::ConversationRowKeys), mapOf(a.key to true))
        val visited = mutableListOf<String>()
        val index = OutputIndex()
        val visible = VisibleOutputs(layout, base.keys) { id, log ->
            visited.add(id)
            index.ranges(id, log)
        }
        fun burst(tool: StreamItem, value: String) =
            base.withItem(tool.withToolOutput("partial")).withItem(tool.withToolOutput(value))
        visible.resolve(burst(a, "x".repeat(500)))
        visited.clear()
        val sibling = visible.resolve(burst(a, "x".repeat(800)))
        assertEquals(listOf(a.key), visited)
        assertEquals(3, sibling.ranges.getValue(a.key).size)
        visited.clear()
        val other = visible.resolve(burst(b, "\n".repeat(16)))
        assertEquals(base.keys, visited.toSet())
        assertEquals(listOf(0..0), other.ranges[a.key])
        assertEquals(listOf(0..7, 8..15), other.ranges[b.key])

        // The common token is now inside the history, not at the head.
        // Switching from B to A→C must undo B even though A and B collide.
        val branch = burst(a, "x".repeat(500)).withItem(c.withToolOutput("\n".repeat(9)))
        val switched = visible.resolve(branch)
        assertEquals(branch.mapValues { reference(it.value.output) }, switched.ranges)
        assertEquals(listOf(0..0), switched.ranges[b.key])
        assertEquals(listOf(0..7, 8..15), other.ranges[b.key])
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
            assertEquals(expected, actual.ranges)
            assertEquals(layout.entries(expected).map { it.key }, actual.entries.map { it.key })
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

    @Test fun reopeningTwoLogsAfterFoldTargetsCorrectedFirstBlockAndRestoresNeighbor() {
        val first = StreamItem("a", "commandExecution", turnId = "t", output = "a".repeat(6000))
        val second = StreamItem("b", "fileChange", turnId = "t", output = "b".repeat(3000))
        val items = emptyMap<String, StreamItem>().withItem(first).withItem(second)
        val rows = conversationRows(items.values).map(::ConversationRowKeys)
        val index = OutputIndex()
        fun layout(open: Boolean): VisibleOutputs {
            val layout = ChatLayout(rows, mapOf(first.key to open))
            return VisibleOutputs(layout, items.keys, index::ranges)
        }
        val visible = layout(true)
        val updated = items.withItem(second.withToolOutput("more\n".repeat(32), append = true))
        val before = visible.resolve(updated)
        index.retain(visible.ids)
        val folded = layout(false)
        val corrected = items.withItem(first.withToolOutput("修正后的输出"))
        assertEquals("strip:${first.key}", folded.resolve(updated).entries.single().key)
        index.retain(folded.ids)
        assertTrue(folded.resolve(corrected).ranges.isEmpty())

        val reopened = layout(true).resolve(corrected)
        val expected = reference(second.output).asReversed().map { "output:${it.first}:${second.key}" } +
            listOf("tool:${second.key}", "output:0:${first.key}", "tool:${first.key}", "strip:${first.key}")
        assertEquals(expected, reopened.entries.map { it.key })
        val anchor = ToggleAnchor("strip:${first.key}", before.entries.lastIndex, 2)
        val target = requireNotNull(anchor.resolve(reopened, 0))
        val block = reopened.entries[target] as ChatEntry.Output
        assertEquals("output:0:${first.key}", block.key)
        assertEquals("修正后的输出", corrected.getValue(block.id).log.substring(block.range))
        assertEquals(reference(updated.getValue(second.key).output), before.ranges[second.key])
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
        val old = first.resolve(items).ranges.getValue(a.key)
        index.retain(first.ids)
        val switched = visible(b.key)
        assertEquals(setOf(b.key), switched.resolve(items).ranges.keys)
        index.retain(switched.ids)
        // A click that precomputes a split can be superseded before layout.
        val prepared = index.ranges(a.key, a.log)
        assertNotSame(old, prepared)
        index.retain(switched.ids)
        assertNotSame(prepared, index.ranges(a.key, a.log))
        val hidden = visible()
        val changed = items.withItem(a.withToolOutput("\n".repeat(800)))
        assertEquals(0, hidden.resolve(changed).ranges.size)
        index.retain(hidden.ids)
        val reopened = visible(a.key, b.key).resolve(changed).ranges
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
        val initial = outputs.resolve(items).ranges
        var previous = initial
        var legacyUnits = 0
        var materialized = 0
        repeat(20) { tick ->
            for (key in open) {
                val next = items.getValue(key).withToolOutput(".", append = true)
                assertFalse(next.log.isMaterialized)
                items[key] = next
            }
            val snapshot = outputs.resolve(items)
            val ranges = snapshot.ranges
            val expected = log + ".".repeat(tick + 1)
            val blocks = reference(expected)
            val entries = snapshot.entries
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

    @Test fun thirtyRollingLogsReleaseTheirIndexesAfterCopyFoldAndSwitch() {
        val empty = OutputIndex.Storage(0, 0, 0, 0)
        for (line in listOf("trace 1234567890123\n", "a\n")) {
            val dense = line == "a\n"
            val ids = (1..30).map { "log$it" }.toSet()
            val index = OutputIndex()
            val texts = ids.associateWith { StreamText.of(line.repeat(MAX_TOOL_OUTPUT / line.length)) }
                .toMutableMap()
            val flat = texts.getValue("log1").toString()
            for ((id, text) in texts) index.ranges(id, text)
            index.retain(ids)
            var expected = flat
            repeat(20) { tick ->
                val delta = line[tick % line.length].toString()
                expected = expected.drop(1) + delta
                val ranges = reference(expected)
                for (id in ids) {
                    val text = texts.getValue(id).append(delta, MAX_TOOL_OUTPUT)
                    texts[id] = text
                    assertEquals(ranges, index.ranges(id, text))
                    assertFalse(text.isMaterialized)
                }
            }
            val all = index.rollingStorage()
            // Each log owns its exact ranges and line offsets. Temporary
            // work arrays are shared across all 30 logs, not counted per ID.
            // First block starts at offset 1 and retains its original line
            // index; the second block contains all 20 new characters.
            val lines = (flat.count { it == '\n' } + 20 / line.length) * 30 * Short.SIZE_BYTES
            assertEquals(if (dense) OutputIndex.Storage(60, lines, 75_000, 36_864)
                else OutputIndex.Storage(60, lines, 7_500, 2_304), all)
            val saved = index.ranges("log1", texts.getValue("log1"))
            for (id in ids) {
                val text = texts.getValue(id)
                assertEquals(expected, text.toString())
                val next = text.append("!", MAX_TOOL_OUTPUT)
                assertEquals(reference(expected.drop(1) + "!"), index.ranges(id, next))
                assertFalse(next.isMaterialized)
            }
            assertEquals(60, index.rollingStorage().blocks)
            index.retain(setOf("log1"))
            assertEquals(2, index.rollingStorage().blocks)
            index.retain(emptySet())
            assertEquals(empty, index.rollingStorage())
            // A different conversation can reuse the same tool ID.
            val other = StreamText.of("new")
            assertEquals(reference("new"), index.ranges("log1", other))
            assertEquals(empty, index.rollingStorage())
            assertEquals(reference(expected), saved)
        }
    }

    @Test fun rollingWindowsRescanOnlyNewStorageAndKeepEarlierRangesImmutable() {
        for (line in listOf("abcdefghij", "trace 1234567890123\n", "a\n")) {
            var flat = line.repeat(MAX_TOOL_OUTPUT / line.length)
            var text = StreamText.of(flat)
            var scanned = 0
            val index = OutputIndex { scanned += it }
            val initial = index.ranges("log", text)
            scanned = 0
            var fullScan = 0
            var changed = 0
            var previous = initial
            val saved = mutableListOf<Pair<List<IntRange>, String>>()
            repeat(600) { tick ->
                val delta = line[tick % line.length].toString()
                text = text.append(delta, MAX_TOOL_OUTPUT)
                flat = flat.drop(1) + delta
                val expected = reference(flat)
                fullScan += flat.length
                val actual = index.ranges("log", text)
                assertEquals(expected, actual)
                assertFalse(text.isMaterialized)
                changed += expected.indices.count { expected[it] != previous.getOrNull(it) }
                if (line == "abcdefghij") assertSame(initial, actual)
                if (tick == 0 || tick % 256 == 255 || tick == 256 || tick == 599) saved.add(actual to flat)
                previous = actual
            }
            // Includes building the first rolling index and scanning each
            // rewritten suffix, not prefix comparisons or boundary probes.
            assertEquals(12_000_000, fullScan)
            assertEquals(89_707, scanned)
            assertEquals(when (line) {
                "abcdefghij" -> 0
                "a\n" -> 750_300
                else -> 75_570
            }, changed)
            for ((ranges, value) in saved) assertEquals(reference(value), ranges)
            assertEquals(flat, text.toString())
        }
    }

    @Test fun rollingSeamsKeepPairsAndHandleCorrectionsBacktrackingAndCopiedText() {
        val index = OutputIndex()
        fun read(text: StreamText, expected: String): List<IntRange> {
            val before = text.isMaterialized
            val actual = index.ranges("cmd", text)
            assertEquals(reference(expected), actual)
            assertEquals(expected, actual.joinToString("") { text.substring(it) })
            assertEquals(before, text.isMaterialized)
            return actual
        }
        for (pair in listOf("\r\n", "😀")) {
            // After dropping one unit, the 51st width boundary is exactly
            // between two storage strings and also between the two chars.
            val width = 384 * 51
            val prefix = "x".repeat(width) + pair.first()
            val suffix = pair.last() + "\n".repeat(7) + "y".repeat(MAX_TOOL_OUTPUT - width - 9)
            val initial = StreamText.of(prefix).append(suffix, MAX_TOOL_OUTPUT)
            val flat = prefix + suffix
            read(initial, flat)
            val rolled = initial.append("!", MAX_TOOL_OUTPUT)
            val shifted = flat.drop(1) + "!"
            val saved = read(rolled, shifted)
            assertEquals(width - 1, saved[51].first)
            read(rolled.append("\n", MAX_TOOL_OUTPUT), shifted.drop(1) + "\n")
            read(initial, flat)
            val corrected = "😀" + "\n".repeat(MAX_TOOL_OUTPUT - 2)
            val replacement = StreamText.of(corrected)
            read(replacement, corrected)
            val shorter = replacement.append("a", MAX_TOOL_OUTPUT)
            val tail = corrected.drop(2) + "a"
            assertEquals(MAX_TOOL_OUTPUT - 1, shorter.length)
            assertEquals(tail, shorter.toString())
            read(shorter, tail)
            read(shorter.append("b", MAX_TOOL_OUTPUT), tail + "b")
            read(rolled, shifted)
            assertEquals(reference(shifted), saved)
        }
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
