package dev.codexui.ui

import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.ThreadSummary
import dev.codexui.ui.conversation.ActivityExpansion
import dev.codexui.ui.conversation.activitySegments
import dev.codexui.ui.conversation.conversationRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationRowsTest {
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
        assertEquals("推理 · 命令 ×2 · 文件变更", rows.last().summary)
    }

    @Test fun activityOnlyRowsNeverAttachToAnotherTurnOrAcrossSteering() {
        val tool = StreamItem("c", "commandExecution", turnId = "1")
        val user = StreamItem("u", "userMessage", "more", "1")
        val reply = StreamItem("a", "agentMessage", "answer", "1")
        val rows = conversationRows(listOf(tool, user, reply, tool.copy(turnId = "2"),
            reply.copy(turnId = "2", text = "")))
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
        assertEquals(history, HistoryState.from(state.copy(items = mapOf(item.key to item), lastAgentText = "delta")))
        assertNotEquals(history, HistoryState.from(state.copy(checkedThreads = setOf("1"))))
        assertNotEquals(history, HistoryState.from(state.copy(threadsCursor = "p2")))
    }

    @Test fun activitySegmentsKeepOrderAndSplitBlueRedTransitions() {
        val activity = listOf(
            StreamItem("r1", "reasoning", turnId = "t"),
            StreamItem("r2", "reasoning", turnId = "t"),
            StreamItem("c1", "commandExecution", turnId = "t"),
            StreamItem("c2", "commandExecution", turnId = "t", status = "failed", completed = true),
            StreamItem("c3", "commandExecution", turnId = "t", status = "failed", completed = true),
            StreamItem("c4", "commandExecution", turnId = "t", status = "completed", completed = true),
            StreamItem("f1", "fileChange", turnId = "t"),
        )
        val segments = activitySegments(activity)
        assertEquals(
            listOf(
                "推理" to false,
                "命令" to false,
                "命令" to true,
                "命令" to false,
                "文件变更" to false,
            ),
            segments.map { it.label to it.failed },
        )
        assertEquals(listOf(2, 1, 2, 1, 1), segments.map { it.count })
        assertEquals(
            listOf("推理 ×2", "命令", "命令 ×2", "命令", "文件变更"),
            segments.map { it.text },
        )
    }

    @Test fun segmentExpansionTracksKeysThroughAppendsSplitsAndCorrections() {
        val a = StreamItem("a", "commandExecution", "first", "t")
        val b = a.copy(id = "b", text = "second")
        val c = a.copy(id = "c", text = "third")
        val search = StreamItem("s", "webSearch", "query", "t")
        val original = activitySegments(listOf(a, b)).single()
        val selected = ActivityExpansion.Closed.toggle(original)
        val appended = activitySegments(listOf(a, b, c, search, a.copy(turnId = "other")))
        assertEquals(listOf(true, false, false), appended.map(selected::shows))
        val split = activitySegments(listOf(a, b.copy(status = "failed"), search, c))
        assertEquals(listOf(true, true, false, false), split.map(selected::shows))
        val partial = selected.toggle(split[1]).toggle(split[2])
        assertEquals(listOf(true, false, true, false), split.map(partial::shows))
        assertEquals(listOf(true, true, false), activitySegments(listOf(a, b, search, c)).map(partial::shows))
        val exceptSearch = ActivityExpansion.All.toggle(split[2])
        assertEquals(listOf(true, true, false, true), split.map(exceptSearch::shows))
        assertEquals(ActivityExpansion.All, exceptSearch.toggle(split[2]))
    }

    @Test fun reasoningAndEmptyStepsIgnoreLocalTaps() {
        val labels = activitySegments(listOf(
            StreamItem("r", "reasoning", "summary"),
            StreamItem("s", "webSearch"),
            StreamItem("c", "commandExecution", output = "output only"),
        ))
        val closed = ActivityExpansion.Closed
        assertEquals(closed, closed.toggle(labels[0]))
        assertEquals(closed, closed.toggle(labels[1]))
        assertNotEquals(closed, closed.toggle(labels[2]))
    }
}
