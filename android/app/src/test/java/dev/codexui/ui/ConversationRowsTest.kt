package dev.codexui.ui

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.withToolOutput
import dev.codexui.state.CodexReducer
import dev.codexui.ui.conversation.ActivityStatus
import dev.codexui.ui.conversation.ActivitySummary
import dev.codexui.ui.conversation.activityStatus
import dev.codexui.ui.conversation.conversationRows
import dev.codexui.ui.conversation.ChatEntry
import dev.codexui.ui.conversation.ConversationRowKeys
import dev.codexui.ui.conversation.ChatLayout
import dev.codexui.ui.conversation.OutputIndex
import dev.codexui.ui.conversation.ToggleAnchor
import dev.codexui.ui.conversation.VisibleOutputs
import dev.codexui.ui.conversation.VisibleStrip
import dev.codexui.ui.conversation.outputRanges
import dev.codexui.domain.TokenUsage
import dev.codexui.domain.ConnectionStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationRowsTest {
    @Test fun previewGroupingKeepsChunkedRepliesLazyAndReusesTheMessageKey() {
        val whitespace = StreamText.of(" ".repeat(300)).append("\t\n")
        val blank = StreamItem("a", "agentMessage", turnId = "t").copy(body = whitespace)
        val tool = StreamItem("c", "commandExecution", turnId = "t")
        val pending = conversationRows(listOf(tool, blank)).single()
        assertEquals("activity:${tool.key}", ConversationRowKeys(pending).key)
        assertFalse(whitespace.isMaterialized)

        val reply = blank.copy(body = whitespace.append("正文"))
        val history = (1..200).map { reply.copy(turnId = "old$it") }
        val keys = conversationRows(history + tool + reply).map(::ConversationRowKeys)
        assertEquals(201, keys.size)
        assertEquals(201, keys.map { it.key }.toSet().size)
        assertTrue(keys.all { it.message === it.key })
        assertTrue(keys.dropLast(1).all { it.activity.isEmpty() })
        assertEquals(listOf(tool.key), keys.last().activity)
        assertFalse(reply.body.isMaterialized)
        assertEquals(" ".repeat(300) + "\t\n正文", reply.text)
    }

    @Test fun collapsedOutputsStayLazyUntilSelectedAndUseTheLatestSnapshot() {
        val original = "x".repeat(19_999)
        val first = StreamItem("cmd", "commandExecution", turnId = "t", output = original)
            .withToolOutput("😀", append = true)
        val second = first.copy(id = "other").withToolOutput("\n", append = true)
        val items = listOf(first, second).associateBy { it.key }
        val rows = conversationRows(items.values).map(::ConversationRowKeys)
        val folded = ChatLayout(rows, emptyMap())
        val expanded = ChatLayout(rows, mapOf(first.key to true))
        val index = OutputIndex()
        assertTrue(VisibleOutputs(folded, items.keys, index::ranges).resolve(items).ranges.isEmpty())
        assertTrue(VisibleOutputs(expanded, emptySet(), index::ranges).resolve(items).ranges.isEmpty())
        assertTrue(first.outputTruncated)
        assertEquals(20_000, first.log.length)
        assertFalse(first.log.isMaterialized)
        assertFalse(second.log.isMaterialized)

        val visible = VisibleOutputs(expanded, setOf(second.key), index::ranges)
        val ranges = visible.resolve(items).ranges
        assertEquals(setOf(second.key), ranges.keys)
        assertFalse(first.log.isMaterialized)
        assertFalse(second.log.isMaterialized)
        assertEquals("😀\n", second.log.substring(19_997..19_999))
        assertFalse(second.log.isMaterialized)
        assertEquals(original.drop(2) + "😀\n", second.output)
        // Copying a collapsed tool reads its own retained tail, not its sibling's.
        assertEquals(original.drop(1) + "😀", first.output)
        val correction = second.withToolOutput("\n".repeat(20_000))
        val updated = items + (second.key to correction)
        val latest = visible.resolve(updated).ranges
        assertFalse(correction.outputTruncated)
        assertEquals(2500, latest.getValue(second.key).size)
        assertEquals("\n".repeat(20_000), correction.output)
    }

    @Test fun visibleStripReusesOnlyUnchangedToolsAndReply() {
        val log = StreamItem("log", "commandExecution", "test", "t1", output = "old")
        val body = StreamItem("a", "agentMessage", "first", "t1")
        val other = body.copy(turnId = "t2")
        val items = listOf(log, body, other).associateBy { it.key }
        val resolver = VisibleStrip(ConversationRowKeys(conversationRows(items.values).first()))
        val initial = resolver.resolve(items)
        assertSame(initial, resolver.resolve(items + (other.key to other.copy(body = StreamText.of("second")))))
        val changed = items + (log.key to log.copy(log = StreamText.of("new"), completed = true, status = "failed"))
        val updated = resolver.resolve(changed)
        assertEquals("new", updated.activity.single().output)
        assertEquals(1, updated.summary().failures)
        val corrected = body.copy(body = StreamText.of("corrected"))
        assertEquals("corrected", resolver.resolve(changed + (body.key to corrected)).message?.text)
        assertEquals(initial, resolver.resolve(items))
    }

    @Test fun deltasDoNotInvalidateUnrelatedSurfacesButUsageAndDisconnectDo() {
        val active = ConversationState(threadId = "t", connection = ConnectionStatus.CONNECTED)
        val reply = StreamItem("a", "agentMessage", "new")
        val next = active.copy(items = mapOf("a" to reply), lastReply = reply.body)
        assertEquals(active.shellState(), next.shellState())
        assertEquals(active.chatHeader(), next.chatHeader())
        assertEquals(active.composerState(), next.composerState())
        assertEquals(active.settingsState(), next.settingsState())
        val usage = next.copy(usage = TokenUsage(modelContextWindow = 100, lastInputTokens = 90))
        assertNotEquals(next.chatHeader(), usage.chatHeader())
        assertNotEquals(next.settingsState(), usage.settingsState())
        val offline = usage.copy(connection = ConnectionStatus.DISCONNECTED)
        assertNotEquals(offline.shellState(), usage.shellState())
        assertNotEquals(offline.composerState(), usage.composerState())
        assertEquals(false, offline.settingsState().active)
    }

    @Test fun outputSlicesReassembleLosslesslyAndStayInExecutionOrder() {
        val output = "a".repeat(383) + "😀" + "\r\n".repeat(500) + "b".repeat(14_000)
        val ranges = outputRanges(output)
        assertTrue(ranges.all { it.count() in 1..384 && !output[it.first].isLowSurrogate() })
        assertEquals(output, ranges.joinToString("") { output.substring(it) })
        val tools = (1..30).map { StreamItem("$it", "commandExecution", "task", "t", output = output) }
        val reply = StreamItem("a", "agentMessage", "body", "t")
        val rows = conversationRows(tools + reply).map(::ConversationRowKeys)
        val logs = tools.associate { it.key to ranges }
        val folded = ChatLayout(rows, emptyMap()).entries(logs)
        assertEquals(listOf("strip", "agentMessage"), folded.map { it.contentType })
        val entries = ChatLayout(rows, mapOf(tools.first().key to true)).entries(logs).asReversed()
        assertEquals(entries.size, entries.map { it.key }.toSet().size)
        assertEquals(tools.map { it.key }, entries.filterIsInstance<ChatEntry.Tool>().map { it.id })
        assertEquals(30 * ranges.size, entries.count { it is ChatEntry.Output })
        assertEquals(folded.first().key, entries[1].key)
    }

    @Test fun outputIndexReusesOnlyCompleteBlocksAndHandlesReplacements() {
        val index = OutputIndex()
        val prefix = "x".repeat(384 * 4 - 1)
        for (pair in listOf("\r\n", "😀")) {
            val partial = prefix + pair.first()
            val initial = StreamText.of(partial)
            val before = index.ranges("a", initial)
            assertSame(before, index.ranges("a", initial))
            val full = prefix + pair + "next"
            val after = index.ranges("a", initial.append(pair.last() + "next"))
            assertSame(before.first(), after.first())
            assertEquals(outputRanges(full), after)
            assertEquals(383, after[3].count())
            val corrected = "\n".repeat(16) + full.drop(16)
            assertEquals(outputRanges(corrected), index.ranges("a", StreamText.of(corrected)))
            val shifted = corrected.drop(10) + "0123456789"
            assertEquals(outputRanges(shifted), index.ranges("a", StreamText.of(shifted)))
            index.retain(emptySet())
            assertTrue(index.ranges("a", StreamText.of("")).isEmpty())
        }
    }

    @Test fun longOutputAnchorUsesTheNewListAndTracksTheButtonAcrossConcurrentChanges() {
        val command = StreamItem("log", "commandExecution", "test", "t200", output = "x".repeat(19_992))
        val replies = (1..199).map { StreamItem("a", "agentMessage", "reply", "t$it") }
        fun snapshot(items: List<StreamItem>, open: Boolean): VisibleOutputs.Snapshot {
            val rows = conversationRows(items).asReversed().map(::ConversationRowKeys)
            val layout = ChatLayout(rows, mapOf(command.key to true))
            val outputs = if (open) setOf(command.key) else emptySet()
            return VisibleOutputs(layout, outputs, OutputIndex()::ranges).resolve(items.associateBy { it.key })
        }
        val chunks = outputRanges(command.output)
        val closed = snapshot(replies + command, false)
        val opened = snapshot(replies + command, true)
        val button = "tool:${command.key}"
        val first = "output:0:${command.key}"
        val opening = ToggleAnchor(button, chunks.size, 1)
        assertNotEquals(first, closed.entries[chunks.lastIndex].key)
        assertEquals(first, opened.entries[requireNotNull(opening.resolve(opened, 0))].key)
        // Another item and the error banner arrived between click and layout.
        val shifted = snapshot(replies + command + command.copy(id = "other"), true)
        assertEquals(first, shifted.entries[requireNotNull(opening.resolve(shifted, 1)) - 1].key)
        assertEquals(1, ToggleAnchor(button, 0, 0).resolve(closed, 1))
        assertNull(opening.resolve(snapshot(replies, false), 0))
    }

    @Test fun displacedButtonsSkipAllThirtyLongLogs() {
        val tools = (1..30).map { StreamItem("$it", "commandExecution", turnId = "t") }
        val items = tools.associateBy { it.key }
        val first = tools.first().key
        val rows = conversationRows(tools).map(::ConversationRowKeys)
        val layout = ChatLayout(rows, mapOf(first to true))
        // A retained 20,000-newline log has 2,500 blocks. A failed prediction
        // outside the list must not inspect any of their individual ranges.
        val blocks = object : AbstractList<IntRange>() {
            override val size = 2_500
            override fun get(index: Int): IntRange = error("unexpected block read: $index")
        }
        val snapshot = VisibleOutputs(layout, items.keys) { _, _ -> blocks }.resolve(items)
        val strip = tools.size * (blocks.size + 1)
        assertEquals(strip + 1, snapshot.entries.size)
        assertEquals(strip, ToggleAnchor("strip:$first", 0, 1).resolve(snapshot, 1))
        for ((i, tool) in tools.asReversed().withIndex()) {
            val anchor = ToggleAnchor("tool:${tool.key}", 0, 1)
            assertEquals(i * (blocks.size + 1) + blocks.size, anchor.resolve(snapshot, 1))
        }
        assertNull(ToggleAnchor("tool:missing", 0, 0).resolve(snapshot, 1))
    }

    @Test fun sparseOutputsKeepOtherToolsAndMessagesAtTheRightIndices() {
        val items = (1..3).flatMap { turn ->
            listOf(StreamItem("a", "agentMessage", "reply", "$turn"),
                StreamItem("cmd", "commandExecution", "command", "$turn"),
                StreamItem("file", "fileChange", "file", "$turn"))
        }
        val rows = conversationRows(items).asReversed().map(::ConversationRowKeys)
        val layout = ChatLayout(rows, rows.associate { it.activity.first() to true })
        val base = layout.entries(emptyMap())
        val open = mapOf(items[1].key to outputRanges("a".repeat(900)),
            items.last().key to outputRanges("b".repeat(400)))
        val entries = layout.entries(open)
        val expected = base.flatMap { entry ->
            if (entry !is ChatEntry.Tool) listOf(entry.key)
            else open[entry.id].orEmpty().asReversed().map { "output:${it.first}:${entry.id}" } + entry.key
        }
        assertEquals(expected, entries.map { it.key })
        assertEquals(base, entries.filterNot { it is ChatEntry.Output })
        assertEquals(base.size, layout.entries(emptyMap()).size)
        assertEquals(expected, entries.map { it.key })
    }

    @Test fun toolsBeforeAndAfterMessagesAttachOnlyToTheLastReply() {
        val reason = StreamItem("r", "reasoning", "summary", "t")
        val cmd = StreamItem("c", "commandExecution", "cmd", "t", output = "stdout")
        val progress = StreamItem("p", "agentMessage", "working", "t")
        val reply = StreamItem("a", "agentMessage", "answer", "t")
        val files = StreamItem("f", "fileChange", "file", "t")
        val later = cmd.copy(id = "c2")
        val rows = conversationRows(listOf(reason, progress, cmd, reply, later, files))
        assertEquals(listOf(progress, reply), rows.map { it.message })
        assertEquals(listOf(reason, cmd, later, files), rows.last().activity)
        assertEquals("推理 · 命令 ×2 · 文件变更", rows.last().summary().categories)
    }

    @Test fun toolResultsAndTurnOutcomesAreIndependent() {
        fun commands(vararg statuses: String) = conversationRows(statuses.mapIndexed { i, status ->
            // A resumed, still-running turn marks all items completed=false.
            StreamItem("$i", "commandExecution", turnId = "t", status = status)
        }).single()
        val mixed = commands("completed", "failed", "inProgress", "declined", "interrupted")
        assertEquals(ActivitySummary("命令 ×5", 1, 1, 1, true, null), mixed.summary())
        assertEquals(listOf(ActivityStatus.COMPLETED, ActivityStatus.FAILED, ActivityStatus.RUNNING,
            ActivityStatus.DECLINED, ActivityStatus.INTERRUPTED), mixed.activity.map { it.activityStatus })
        val failures = commands("failed", "failed")
        assertEquals(ActivitySummary("命令 ×2", 2, 0, 0, false, null), failures.summary("completed"))
        assertNull(failures.summary().turn)
        val ok = commands("completed")
        assertEquals(ActivitySummary("命令", 0, 0, 0, false, null), ok.summary("completed"))
        assertEquals(ok.summary().copy(turn = "回合失败"), ok.summary("failed"))
        assertEquals(ok.summary().copy(turn = "回合已中断"), ok.summary("interrupted"))
        assertEquals(ActivityStatus.ENDED, mixed.activity[2].copy(completed = true).activityStatus)
    }

    @Test fun repeatedAndCorrectedResultsMatchRestoredSnapshot() {
        fun command(id: String, status: String) =
            """{"id":"$id","type":"commandExecution","status":"$status"}"""
        fun ConversationState.finish(item: String): ConversationState {
            val params = Json.parseToJsonElement("""{"turnId":"t","item":$item}""").jsonObject
            return CodexReducer.reduce(this, CodexAction.Notification(CodexEvent("item/completed", params)))
        }
        fun ConversationState.summary() = conversationRows(items.values).single().summary()
        val first = command("a", "failed")
        val second = command("b", "failed")
        val corrected = command("a", "completed")
        val repeated = ConversationState(turnId = "t").finish(first).finish(first)
        assertEquals(ActivitySummary("命令", 1, 0, 0, false, null), repeated.summary())
        val both = repeated.finish(second)
        assertEquals(2, both.summary().failures)
        val latest = both.finish(corrected)
        assertEquals(ActivitySummary("命令 ×2", 1, 0, 0, false, null), latest.summary())
        val snapshot = Json.parseToJsonElement(
            """{"id":"t","status":"inProgress","items":[$corrected,$second]}""",
        ).jsonObject
        val restored = CodexReducer.reduce(ConversationState(),
            CodexAction.ThreadSelected("mock", turns = listOf(snapshot)))
        assertEquals(latest.summary(), restored.summary())
        assertEquals(0, latest.finish(command("b", "completed")).summary().failures)
    }

    @Test fun activityOnlyRowsNeverAttachToAnotherTurnOrAcrossSteering() {
        val tool = StreamItem("c", "commandExecution", turnId = "1")
        val user = StreamItem("u", "userMessage", "more", "1")
        val reply = StreamItem("a", "agentMessage", "answer", "1")
        val rows = conversationRows(listOf(tool, user, reply, tool.copy(turnId = "2"),
            reply.copy(turnId = "2", body = StreamText.of(""))))
        assertEquals(4, rows.size)
        assertNull(rows.first().message)
        assertEquals(user, rows[1].message)
        assertEquals(reply, rows[2].message)
        assertNull(rows.last().message)
        assertNotEquals(rows.first().key, rows.last().key)
    }

    @Test fun historySnapshotIgnoresChatDeltasButNotSelectionOrPageChanges() {
        val state = ConversationState(threads = listOf(ThreadSummary("1")))
        val history = HistoryState.from(state)
        val item = StreamItem("a", "agentMessage", "delta", "1")
        assertEquals(history, HistoryState.from(state.copy(items = mapOf(item.key to item), lastReply = item.body)))
        assertNotEquals(history, HistoryState.from(state.copy(checkedThreads = setOf("1"))))
        assertNotEquals(history, HistoryState.from(state.copy(threadsCursor = "p2")))
    }
}
