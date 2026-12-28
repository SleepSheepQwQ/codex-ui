package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.string
import dev.codexui.domain.toPluginContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexReducerTest {
    private fun ConversationState.note(method: String, raw: String) = CodexReducer.reduce(
        this, CodexAction.Notification(CodexEvent(method, Json.parseToJsonElement(raw).jsonObject)),
    )

    @Test
    fun reducesTurnLifecycleAndAgentDelta() {
        val started = CodexReducer.reduce(
            ConversationState(),
            CodexAction.Notification(
                CodexEvent(
                    "turn/started",
                    buildJsonObject { put("turnId", "turn-1") },
                ),
            ),
        )
        assertTrue(started.busy)
        assertEquals("turn-1", started.turnId)

        val streaming = CodexReducer.reduce(
            started,
            CodexAction.Notification(
                CodexEvent(
                    "item/agentMessage/delta",
                    buildJsonObject {
                        put("itemId", "item-1")
                        put("delta", "hello")
                    },
                ),
            ),
        )
        assertEquals("hello", streaming.items.values.single { it.id == "item-1" }.text)
        assertEquals("hello", streaming.lastAgentText)

        val completed = CodexReducer.reduce(
            streaming,
            CodexAction.Notification(
                CodexEvent("turn/completed", buildJsonObject {}),
            ),
        )
        assertEquals(false, completed.busy)
        assertEquals(1, completed.turnCount)
        assertEquals(ConnectionStatus.DISCONNECTED, completed.connection)
    }

    @Test
    fun ignoresUnscopedCompletionWhenNoTurnIsActive() {
        val state = ConversationState(threadId = "thread-1", turnCount = 4)
        val result = CodexReducer.reduce(
            state,
            CodexAction.Notification(CodexEvent("turn/completed", buildJsonObject {})),
        )
        assertEquals(state, result)
    }

    @Test
    fun terminalNotificationsWinOverDelayedAcknowledgementsAndDuplicateEvents() {
        for (status in listOf("failed", "completed", "interrupted")) {
            val initial = ConversationState(threadId = "t", submitting = true, lastAgentText = "previous")
            val start = """{"threadId":"t","turn":{"id":"r","status":"inProgress","items":[]}}"""
            val active = initial.note("turn/started", start)
                .note("thread/status/changed", """{"threadId":"t","status":{"type":"idle"}}""")
            assertTrue(active.busy)
            assertNull(active.lastAgentText)
            val error = if (status == "failed") """{"message":"failed to run"}""" else "null"
            val terminal = """{"threadId":"t","turn":{"id":"r","status":"$status","items":[],"error":$error}}"""
            assertSame(initial, initial.note("turn/completed", terminal)) // An unrelated UI submission.
            val fast = initial.copy(awaitingTurn = true).note("turn/completed", terminal)
            assertEquals(1, fast.turnCount)
            assertNull(fast.lastAgentText)
            assertSame(fast, CodexReducer.reduce(fast, CodexAction.TurnSelected("r", "t")))
            val done = active.note("turn/completed", terminal)
            assertFalse(done.busy)
            assertEquals(status, done.lastTurnStatus)
            assertEquals(if (status == "failed") "failed to run" else null, done.lastError?.string("message"))
            assertEquals(1, done.turnCount)
            assertSame(done, CodexReducer.reduce(done, CodexAction.TurnSelected("r", "t")))
            assertSame(done, CodexReducer.reduce(done, CodexAction.TurnSelected("new", "other")))
            assertSame(done, done.note("turn/started", start))
            assertSame(done, done.note("turn/completed", terminal))
            assertSame(done, done.note("item/agentMessage/delta",
                """{"threadId":"t","turnId":"r","itemId":"i","delta":"late"}"""))
        }
    }

    @Test
    fun combinesReasoningAndToolOutputAndPreservesMeasuredUsage() {
        val streaming = ConversationState(threadId = "t", busy = true, turnId = "r")
            .note("item/reasoning/summaryTextDelta", """{"turnId":"r","itemId":"think","delta":"plan"}""")
            .note("item/commandExecution/outputDelta", """{"turnId":"r","itemId":"cmd","delta":"out"}""")
            .note("item/fileChange/outputDelta", """{"turnId":"r","itemId":"patch","delta":"diff"}""")
            .note("thread/tokenUsage/updated", """
                {"threadId":"t","turnId":"r","tokenUsage":{"modelContextWindow":200,
                 "last":{"inputTokens":60,"cachedInputTokens":10},
                 "total":{"totalTokens":540,"outputTokens":42}}}
            """)
        val done = streaming.note("turn/completed", """
            {"threadId":"t","turn":{"id":"r","status":"completed","items":[
              {"id":"cmd","type":"commandExecution","command":"pwd","aggregatedOutput":null},
              {"id":"answer","type":"agentMessage","text":"answer"}]}}
        """)
        val rows = done.items.values.associateBy { it.id }
        assertTrue(rows.values.all { it.completed })
        assertEquals("plan", rows.getValue("think").text)
        assertEquals("out", rows.getValue("cmd").output)
        assertEquals("pwd", rows.getValue("cmd").text)
        assertEquals("diff", rows.getValue("patch").output)
        val context = done.toPluginContext()
        assertEquals("answer", context.lastAgentText)
        assertEquals(140L, context.free)
        assertEquals(540L, context.usedTotal)
        assertEquals(42L, context.output)
        assertEquals(10L, context.cached)
        assertEquals(30.0, checkNotNull(context.usedPercent), 0.001)
    }
}
