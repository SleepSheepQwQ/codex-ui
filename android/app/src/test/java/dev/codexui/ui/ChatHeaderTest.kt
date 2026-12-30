package dev.codexui.ui

import dev.codexui.domain.CodexAction
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.TokenUsage
import dev.codexui.domain.threadSelection
import dev.codexui.state.CodexReducer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatHeaderTest {
    private val active = ConversationState(
        connection = ConnectionStatus.CONNECTED, threadId = "a", threadTitle = "Alpha",
        model = "m", effort = "high", models = listOf(ModelOption("m", supportedEfforts = listOf("high"))),
        usage = TokenUsage(modelContextWindow = 1000, totalTokens = 6000, lastInputTokens = 236),
        lastTurnStatus = "completed",
    )

    @Test fun usesLastContextNotCumulativeTokensAndOnlyVerifiedEffort() {
        assertEquals(ChatHeader("Alpha", ConnectionStatus.CONNECTED, "m · high · 上下文 24%", "已完成"),
            active.chatHeader())
        assertEquals("m · — · 上下文 —", active.copy(effort = "low", usage = TokenUsage(0)).chatHeader().details)
        assertEquals("— · — · 上下文 24%", active.copy(loadingModels = true).chatHeader().details)
        assertEquals("— · — · 上下文 24%", active.copy(model = "unknown").chatHeader().details)
        assertEquals("进行中", active.copy(busy = true).chatHeader().execution)
        assertEquals("失败", active.copy(lastTurnStatus = "failed").chatHeader().execution)
        assertEquals("已中断", active.copy(lastTurnStatus = "interrupted").chatHeader().execution)
    }

    @Test fun neverShowsOldThreadWhileReconnectingOrCreating() {
        val states = ConnectionStatus.values().filter { it != ConnectionStatus.CONNECTED }
            .map { active.copy(connection = it) } + listOf(active.copy(creatingThread = true), active.copy(resumeFailed = true))
        for (state in states) {
            assertEquals("新对话", state.chatHeader().title)
            assertEquals("— · — · 上下文 —", state.chatHeader().details)
        }
        assertEquals("新对话", ConversationState().chatHeader().title)
    }

    @Test fun titleSurvivesSparsePagesButNotAThreadSwitch() {
        val resume = Json.parseToJsonElement("""{"thread":{"id":"b","name":"Beta"}}""").jsonObject
        val restored = CodexReducer.reduce(active, resume.threadSelection("b"))
        assertEquals("Beta", restored.chatHeader().title)
        assertEquals("m · — · 上下文 —", restored.chatHeader().details)
        assertEquals("空闲", restored.chatHeader().execution)
        val page = CodexAction.ThreadsLoaded(listOf(ThreadSummary("b", name = "Updated"),
            ThreadSummary("c", preview = "Preview")))
        val indexed = CodexReducer.reduce(restored, page)
        assertEquals("Updated", CodexReducer.reduce(indexed, CodexAction.ThreadsLoaded(emptyList())).chatHeader().title)
        val other = CodexReducer.reduce(indexed, CodexAction.ThreadSelected("c"))
        assertEquals("Preview", other.chatHeader().title)
        assertEquals("会话 · d", CodexReducer.reduce(other, CodexAction.ThreadSelected("d")).chatHeader().title)
    }
}
