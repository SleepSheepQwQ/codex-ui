package dev.codexui.plugin

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ThreadChoice
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSessionsTest {
    private fun event(method: String, json: String) = CodexEvent(method, Json.parseToJsonElement(json).jsonObject)
    private fun registry() = PluginSessions().apply {
        for (id in listOf("A", "B", "C", "D")) created(CodexAction.ThreadSelected(
            id, cwd = "/$id", model = "model-$id", effort = "high",
        ))
    }

    @Test
    fun fourThreadsKeepIndependentStateWhenAnotherPageIsSelected() {
        val sessions = registry()
        val ui = ConversationState(threadId = "other", model = "other", cwd = "/other")
        for (id in listOf("D", "B", "A", "C")) {
            assertTrue(sessions.accept(event("turn/started", """{"threadId":"$id","turn":{"id":"r"}}""")))
            sessions.accept(event("thread/tokenUsage/updated", """{"threadId":"$id","turnId":"r",
                "tokenUsage":{"last":{"inputTokens":123}}}"""))
            sessions.accept(event("turn/completed", """{"threadId":"$id","turn":{"id":"r","status":"completed",
                "items":[{"type":"agentMessage","id":"same-item","text":"reply-$id"}]}}"""))
        }
        for (id in listOf("A", "B", "C", "D")) {
            val state = sessions.state(id, ui)
            assertEquals(id, state.threadId)
            assertEquals("model-$id", state.model)
            assertEquals("/$id", state.cwd)
            assertEquals("reply-$id", state.lastAgentText)
            assertEquals(123L, state.usage?.lastInputTokens)
            assertEquals(1, state.knownTurnCount)
            assertFalse(state.busy)
            assertTrue(state.items.isEmpty()) // Monitoring does not retain full transcripts.
        }
    }

    @Test
    fun earlyCompletionWithAnItemButNoStartedFrameSurvivesTheRpcAcknowledgement() {
        val sessions = registry()
        val ui = ConversationState()
        sessions.beginSend("B")
        sessions.accept(event("item/completed", """{"threadId":"B","turnId":"fast",
            "item":{"type":"agentMessage","id":"answer","text":"saved"}}"""))
        val done = event("turn/completed", """{"threadId":"B","turn":{"id":"fast","status":"completed"}}""")
        assertTrue(sessions.accept(done))
        sessions.sent(CodexAction.TurnSelected("fast", "B"))
        sessions.endSend("B")
        val snapshot = sessions.state("B", ui)
        assertEquals("saved", snapshot.lastAgentText)
        assertFalse(snapshot.busy)
        assertNull(snapshot.turnId)
        assertFalse(sessions.accept(done))
        assertEquals(1, sessions.state("B", ui).turnCount)
    }

    @Test
    fun acknowledgementBetweenTheReplyAndTerminalPreservesOnlyTheMatchingTurnText() {
        val sessions = registry()
        val ui = ConversationState()
        sessions.accept(event("item/completed", """{"threadId":"B","turnId":"fast",
            "item":{"type":"agentMessage","id":"answer","text":"saved"}}"""))
        sessions.sent(CodexAction.TurnSelected("fast", "B"))
        assertEquals("saved", sessions.state("B", ui).lastAgentText)
        sessions.accept(event("turn/completed", """{"threadId":"B","turn":{"id":"fast","status":"completed"}}"""))
        assertEquals("saved", sessions.state("B", ui).lastAgentText)
        assertFalse(sessions.state("B", ui).busy)
        sessions.sent(CodexAction.TurnSelected("next", "B"))
        assertNull(sessions.state("B", ui).lastAgentText)
        sessions.accept(event("turn/completed", """{"threadId":"B","turn":{"id":"next","status":"completed"}}"""))
        assertNull(sessions.state("B", ui).lastAgentText)
        assertEquals(2, sessions.state("B", ui).turnCount)
    }

    @Test
    fun newTurnCannotInheritAnOlderReplyWhenItsStartedFrameIsMissing() {
        val sessions = registry()
        sessions.accept(event("turn/completed", """{"threadId":"A","turn":{"id":"old","items":[
            {"type":"agentMessage","id":"i","text":"old reply"}]}}"""))
        sessions.accept(event("turn/completed", """{"threadId":"A","turn":{"id":"new"}}"""))
        assertNull(sessions.state("A", ConversationState()).lastAgentText)
    }

    @Test
    fun staleOrUnidentifiableEventsNeverEndTheActiveTurnOrCreateManagedSessions() {
        val sessions = registry()
        sessions.accept(event("turn/started", """{"threadId":"A","turn":{"id":"active"}}"""))
        assertFalse(sessions.accept(event("turn/completed", """{"threadId":"A","turn":{"id":"old"}}""")))
        assertFalse(sessions.accept(event("turn/completed", """{"turn":{"id":"active"}}""")))
        assertFalse(sessions.accept(event("turn/completed", """{"threadId":"A"}""")))
        assertFalse(sessions.accept(event("turn/started", """{"threadId":"unrelated","turn":{"id":"r"}}""")))
        assertTrue(sessions.accept(event("item/commandExecution/outputDelta", """{
            "threadId":"A","turnId":"active","itemId":"i","delta":"ok"}""")))
        assertEquals("active", sessions.state("A", ConversationState()).turnId)
        assertFalse(sessions.managed("unrelated"))
    }

    @Test
    fun concurrentSendsAreLockedAndUncertainDeliveryRequiresAnAuthoritativeSelection() {
        val sessions = registry()
        sessions.beginSend("A")
        assertTrue(runCatching { sessions.beginSend("A") }.isFailure)
        sessions.beginSend("B")
        assertTrue(sessions.inFlight("A"))
        sessions.uncertain("A")
        sessions.endSend("A")
        assertTrue(runCatching { sessions.beginSend("A") }.isFailure)
        sessions.selected(ConversationState(threadId = "A"))
        sessions.beginSend("A")
        sessions.endSend("A")
        assertFalse(sessions.inFlight("A"))
        assertTrue(sessions.inFlight("B"))
    }

    @Test
    fun explicitDeliveryConfirmationOnlyUnlocksItsOwnThread() {
        val sessions = registry()
        sessions.uncertain("A")
        sessions.uncertain("B")
        sessions.confirmDeliveryChecked("A")
        sessions.beginSend("A")
        sessions.endSend("A")
        assertTrue(runCatching { sessions.beginSend("B") }.isFailure)
        sessions.confirmDeliveryChecked(null)
        assertTrue(sessions.state("B", ConversationState()).deliveryUncertain)
    }

    @Test
    fun removalAndDisconnectRevokeOldTargets() {
        val sessions = registry()
        sessions.removed("A")
        sessions.removed("A") // RPC acknowledgement and notification can both arrive.
        assertFalse(sessions.managed("A"))
        assertTrue(runCatching { sessions.state("A", ConversationState()) }.isFailure)
        assertTrue(runCatching { sessions.beginSend("A") }.isFailure)
        sessions.clear()
        assertFalse(sessions.managed("B"))
        assertTrue(runCatching { sessions.state("B", ConversationState()) }.isFailure)
    }

    @Test
    fun partialHistoryCountRemainsUnknownAndTargetChoicesDoNotUseForegroundDefaults() {
        val sessions = registry()
        sessions.selected(ConversationState(threadId = "B", turnCount = 20, historyCursor = "more"))
        val ui = ConversationState(threadId = "A", model = "foreground", effort = "high",
            threadChoices = mapOf("B" to ThreadChoice("worker", null)))
        val state = sessions.state("B", ui)
        assertNull(state.knownTurnCount)
        assertEquals("worker", state.model)
        assertNull(state.effort)
        assertNull(state.cwd)
    }
}
