package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.domain.TokenUsage
import dev.codexui.domain.threadSelection
import dev.codexui.domain.toPluginContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadHistoryTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun ConversationState.note(method: String, raw: String) =
        CodexReducer.reduce(this, CodexAction.Notification(CodexEvent(method, obj(raw))))

    @Test
    fun restoresHistoryAndContinuesStreamingInPlace() {
        val selected = obj("""
            {"model":"m","reasoningEffort":"high","thread":{
              "id":"t","environments":[{"cwd":"/work"}],"turns":[
                {"id":"a","status":"completed","error":null,"items":[
                  {"id":"u","type":"userMessage","content":[{"type":"text","text":"question"}]},
                  {"id":"r","type":"reasoning","summary":["summary"]},
                  {"id":"c","type":"commandExecution","command":"pwd","aggregatedOutput":"/work"},
                  {"id":"a1","type":"agentMessage","text":"answer"}
                ]},
                {"id":"b","status":"inProgress","items":[{"id":"a2","type":"agentMessage","text":"hel"}]}
              ]}}
        """).threadSelection("t")
        val original = ConversationState(threadId = "old", usage = TokenUsage(1024))
        val state = CodexReducer.reduce(original, selected)
        val rows = state.items.values.associateBy { it.id }
        assertEquals(listOf("u", "r", "c", "a1", "a2"), rows.keys.toList())
        assertEquals("question", rows.getValue("u").text)
        assertEquals("summary", rows.getValue("r").text)
        assertEquals("/work", rows.getValue("c").output)
        assertNull(state.usage)
        assertTrue(state.busy)
        assertEquals("b", state.turnId)
        assertEquals(1, state.turnCount)
        val live = state.note("item/agentMessage/delta", """{"threadId":"t","itemId":"a2","delta":"lo"}""")
        val done = live.note("turn/completed", """{"threadId":"t","turn":{"id":"b","error":null}}""")
        val ctx = done.toPluginContext()
        assertEquals("hello", ctx.lastAgentText)
        assertEquals("high", ctx.effort)
        assertEquals("/work", ctx.cwd)
        assertEquals(2, ctx.turns)
        assertFalse(ctx.busy)
    }

    @Test
    fun ignoresBackgroundThreadsAndStaleCompletion() {
        val state = ConversationState().note("turn/started", """{"threadId":"t","turnId":"active"}""")
        assertEquals("t", state.threadId)
        assertSame(state, state.note("thread/started", """{"thread":{"id":"other"}}"""))
        assertSame(state, state.note("turn/completed", """{"threadId":"other"}"""))
        assertSame(state, state.note("turn/completed", """{"turn":{"id":"previous"}}"""))
        assertSame(state, state.note("item/agentMessage/delta", """{"threadId":"other","itemId":"x","delta":"x"}"""))
    }

    @Test
    fun preservesEarlyDeltaAndAuthoritativeFinalText() {
        val state = ConversationState()
            .note("item/agentMessage/delta", """{"itemId":"a","delta":"early"}""")
            .note("item/started", """{"item":{"type":"agentMessage","text":"","id":"a"}}""")
        assertEquals("early", state.items.values.single { it.id == "a" }.text)
        val done = state.note("item/completed", """{"item":{"type":"agentMessage","text":"final","id":"a"}}""")
            .note("item/agentMessage/delta", """{"itemId":"a","delta":"late"}""")
        assertEquals("final", done.items.values.single { it.id == "a" }.text)
        assertEquals(1, done.items.size)
    }

    @Test
    fun defaultsAndPartialUsageAreNotInvented() {
        val models = listOf(ModelOption("m", isDefault = true, defaultEffort = "high"))
        val initial = CodexReducer.reduce(ConversationState(), CodexAction.ModelsLoaded(models))
        assertEquals("high", initial.effort)
        val missing = initial.note("thread/tokenUsage/updated", """{"tokenUsage":{"modelContextWindow":100,"last":null}}""")
        assertNull(missing.toPluginContext().free)
        assertNull(missing.toPluginContext().usedPercent)
        val full = missing.note("thread/tokenUsage/updated", """{"modelContextWindow":100,"last":{"inputTokens":70}}""")
        assertEquals(30L, full.toPluginContext().free)
    }

    @Test
    fun mergesBufferedEventsWithoutReplayingHistoryOrLosingRepeatedText() {
        val sync = ThreadSync("t")
        sync.record(CodexEvent("item/started", obj(
            """{"threadId":"t","turnId":"r","item":{"id":"i","type":"agentMessage","text":""}}""",
        )))
        for (thread in listOf("t", "other", "t")) {
            sync.record(CodexEvent("item/agentMessage/delta", obj(
                """{"threadId":"$thread","turnId":"r","itemId":"i","delta":"ha"}""",
            )))
        }
        val before = ConversationState(threadId = "other", usage = TokenUsage(42))
        val snapshot = CodexAction.ThreadSelected("t", turns = listOf(obj("""
            {"id":"r","status":"inProgress","items":[{"type":"agentMessage","id":"i","text":"ha"}]}
        """)))
        val state = sync.restore(before, snapshot)
        assertEquals("haha", state.lastAgentText)
        assertEquals("haha", state.items.values.single().text)
        assertNull(state.usage)
        assertEquals(1, state.events.size)
        assertTrue(state.busy)
    }

    @Test
    fun resumeTracksEachPrefixSeparatelyAndStopsSuppressingAfterMismatch() {
        val sync = ThreadSync("t")
        fun record(method: String, raw: String) = sync.record(CodexEvent("item/$method", obj(
            """{"threadId":"t","turnId":"r",$raw}""",
        )))
        record("started", """"item":{"id":"i","type":"agentMessage","text":"a"}""")
        record("started", """"item":{"id":"c","type":"commandExecution"}""")
        record("agentMessage/delta", """"itemId":"i","delta":"b"""")
        record("commandExecution/outputDelta", """"itemId":"c","delta":"12"""")
        record("agentMessage/delta", """"itemId":"i","delta":"x"""")
        record("agentMessage/delta", """"itemId":"i","delta":"c"""")
        record("commandExecution/outputDelta", """"itemId":"c","delta":"3"""")
        record("commandExecution/outputDelta", """"itemId":"c","delta":"3"""")
        val snapshot = CodexAction.ThreadSelected("t", turns = listOf(obj("""
            {"id":"r","status":"inProgress","items":[{"type":"agentMessage","id":"i","text":"abc"},
                {"type":"commandExecution","id":"c","aggregatedOutput":"123"}]}
        """)))
        val state = sync.restore(ConversationState(), snapshot)
        assertEquals("abcxc", state.lastAgentText)
        assertEquals("1233", state.items.values.last().output)
        assertEquals(3, state.events.size)
    }

    @Test
    fun overlappingOlderPagesAndStaleResponsesCannotReplaceCurrentMessages() {
        val latest = obj("""{"id":"r","status":"completed","items":[{"id":"i","type":"agentMessage","text":"latest"}]}""")
        val older = obj("""{"id":"q","status":"completed","items":[{"id":"i","type":"agentMessage","text":"old"}]}""")
        val selection = CodexAction.ThreadSelected("t", turns = listOf(latest), historyCursor = "p2")
        val current = CodexReducer.reduce(ConversationState(), selection)
        assertNull(current.toPluginContext().turns)
        val page = CodexAction.OlderTurns("t", "p2", listOf(older, latest), null)
        assertSame(current, CodexReducer.reduce(current, page.copy(threadId = "other")))
        assertSame(current, CodexReducer.reduce(current, page.copy(cursor = "previous")))
        val done = CodexReducer.reduce(current, page)
        assertSame(done, CodexReducer.reduce(done, page))
        assertEquals(listOf("old", "latest"), done.items.values.map { it.text })
        assertEquals("latest", done.lastAgentText)
        assertEquals(2, done.toPluginContext().turns)
        assertTrue(done.events.isEmpty())
    }
}
