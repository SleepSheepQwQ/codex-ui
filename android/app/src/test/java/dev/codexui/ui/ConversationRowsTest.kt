package dev.codexui.ui

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.ThreadSummary
import dev.codexui.state.CodexReducer
import dev.codexui.ui.conversation.ActivityStatus
import dev.codexui.ui.conversation.ActivitySummary
import dev.codexui.ui.conversation.activityStatus
import dev.codexui.ui.conversation.conversationRows
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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
