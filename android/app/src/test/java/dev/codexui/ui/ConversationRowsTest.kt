package dev.codexui.ui

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.ThreadSummary
import dev.codexui.state.CodexReducer
import dev.codexui.ui.conversation.ActivityExpansion
import dev.codexui.ui.conversation.activitySegments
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

    @Test fun mixedResultsKeepProgressAndDescribeEachColorSegment() {
        // Restoring an active turn sets completed=false even on finished tools.
        val tools = listOf("completed", "inProgress", "error", "DECLINED", "interrupted", "canceled", "cancelled")
            .mapIndexed { i, status -> StreamItem("$i", "commandExecution", turnId = "t", status = status) }
        val row = conversationRows(tools).single()
        assertEquals("1 项失败 · 1 项已拒绝 · 1 项已中断 · 2 项已取消 · 1 项进行中", row.activityNotice)
        val segments = activitySegments(tools)
        assertEquals(listOf(false, true), segments.map { it.failed })
        assertEquals("命令 ×2 · 1 项进行中 · 1 项已完成", segments.first().description)
        assertEquals("命令 ×5 · 1 项失败 · 1 项已拒绝 · 1 项已中断 · 2 项已取消", segments.last().description)
    }

    @Test fun sealedStepsWithoutAnExplicitResultAreNotSuccesses() {
        val item = StreamItem("c", "commandExecution", completed = true)
        for (status in listOf(null, "inProgress")) {
            val steps = listOf(item.copy(status = status))
            assertNull(conversationRows(steps).single().activityNotice)
            assertEquals("命令 · 已结束", activitySegments(steps).single().description)
        }
        assertEquals("命令 · 已完成", activitySegments(listOf(item.copy(status = "completed"))).single().description)
        assertEquals("命令 · 进行中", activitySegments(listOf(item.copy(completed = false))).single().description)
    }

    @Test fun duplicateAndCorrectedToolResultsMatchHistoryWithoutChangingTheTurn() {
        fun command(id: String, status: String) =
            """{"id":"$id","type":"commandExecution","status":"$status"}"""
        fun ConversationState.finish(item: String): ConversationState {
            val params = Json.parseToJsonElement("""{"turnId":"t","item":$item}""").jsonObject
            return CodexReducer.reduce(this, CodexAction.Notification(CodexEvent("item/completed", params)))
        }
        fun ConversationState.row() = conversationRows(items.values).single()
        val failed = command("a", "failed")
        val second = command("b", "failed")
        val fixed = command("a", "completed")
        val repeated = ConversationState(turnId = "t").finish(failed).finish(failed)
        assertEquals("1 项失败", repeated.row().activityNotice)
        val both = repeated.finish(second)
        assertEquals("2 项失败", both.row().activityNotice)
        val corrected = both.finish(fixed)
        assertEquals("1 项失败", corrected.row().activityNotice)
        assertNull(corrected.lastTurnStatus)
        val snapshot = Json.parseToJsonElement(
            """{"id":"t","status":"completed","items":[$fixed,$second]}""",
        ).jsonObject
        val restored = CodexReducer.reduce(ConversationState(),
            CodexAction.ThreadSelected("mock", turns = listOf(snapshot)))
        assertEquals(corrected.row().activityNotice, restored.row().activityNotice)
        val late = restored.finish(command("b", "completed"))
        assertNull(late.row().activityNotice)
        assertEquals("completed", late.finishedTurns["t"])
        assertEquals("命令 ×2 · 已完成", activitySegments(late.row().activity).single().description)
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
