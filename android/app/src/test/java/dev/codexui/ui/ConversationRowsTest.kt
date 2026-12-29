package dev.codexui.ui

import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.ThreadSummary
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
}
