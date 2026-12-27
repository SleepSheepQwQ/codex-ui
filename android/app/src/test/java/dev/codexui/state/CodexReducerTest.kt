package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexReducerTest {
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
        assertEquals("hello", streaming.items.getValue("item-1").text)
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
}
