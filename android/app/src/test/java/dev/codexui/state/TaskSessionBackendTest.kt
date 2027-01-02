package dev.codexui.state

import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.plugin.PluginEventHub
import dev.codexui.tasks.LocalTask
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class TaskSessionBackendTest {
    private fun json(value: String) = Json.parseToJsonElement(value)
    private val task = LocalTask("t", "测试", "只执行指定任务", listOf("有证据"), "ws://test")

    private class Fixture {
        var state = ConversationState(endpoint = "ws://test", connection = ConnectionStatus.CONNECTED)
        var foreground = true
        var epoch = 1L
        val events = PluginEventHub().also { it.begin(epoch) }
        var starts = 0
        var sends = 0
        var onStart: suspend () -> String = { "thread" }
        var onSend: suspend () -> String = { "turn" }
        var rpc: suspend (String, JsonObject, Long) -> JsonElement? = { _, _, _ -> error("不应调用 RPC") }
        val backend = TaskSessionBackend(
            current = { state }, foreground = { foreground }, epoch = { epoch },
            start = { starts++; onStart() }, sendTurn = { _, _ -> sends++; onSend() },
            rpc = { method, params, timeout -> rpc(method, params, timeout) }, events = events,
        )
    }

    @Test
    fun catchesCompletionBeforeSendAcknowledgementAndIgnoresOtherTurns() = runBlocking {
        val f = Fixture()
        f.onSend = {
            f.events.emit(1, CodexEvent("turn/completed", json("""{"turn":{"status":"failed"}}""") as JsonObject), "thread", "other", "错误结果")
            f.events.emit(1, CodexEvent("turn/completed", json("""{"turn":{"status":"completed"}}""") as JsonObject), "thread", "turn", "已验证")
            "turn"
        }
        val thread = f.backend.create(task)
        val turn = f.backend.send(task.copy(threadId = thread), "执行")
        val result = f.backend.await(task.copy(threadId = thread, turnId = turn))
        assertEquals("completed", result.status)
        assertEquals("已验证", result.text)
        assertEquals(1, f.starts)
        assertEquals(1, f.sends)
        assertTrue(runCatching { f.backend.send(task, "不得重放") }.isFailure)
    }

    @Test
    fun refusesBackgroundWrongEndpointAndMissingModelWithoutStarting() = runBlocking {
        val f = Fixture()
        f.foreground = false
        assertNotNull(f.backend.dispatchProblem(task.endpoint))
        assertTrue(runCatching { f.backend.create(task) }.isFailure)
        f.foreground = true
        assertTrue(runCatching { f.backend.create(task.copy(endpoint = "ws://other")) }.isFailure)
        assertTrue(runCatching { f.backend.create(task.copy(model = "missing")) }.isFailure)
        assertEquals(0, f.starts)
    }

    @Test
    fun connectionChangeNeverReplaysAndReleaseDropsExecutionIdentity() = runBlocking {
        val f = Fixture()
        f.onStart = { f.epoch++; "thread" }
        assertTrue(runCatching { f.backend.create(task) }.isFailure)
        assertTrue(runCatching { f.backend.send(task, "不得重放") }.isFailure)
        f.onStart = { "thread" }
        f.backend.create(task)
        f.backend.release(task.id)
        assertTrue(runCatching { f.backend.send(task, "已释放") }.isFailure)
        assertEquals(0, f.sends)
    }

    @Test
    fun pinsCreatedThreadAndAllowsOnlyOneSendEvenAfterUnknownAcknowledgement() = runBlocking {
        val f = Fixture()
        f.backend.create(task)
        assertTrue(runCatching { f.backend.create(task) }.isFailure)
        assertTrue(runCatching { f.backend.send(task.copy(threadId = "other"), "错会话") }.isFailure)
        assertEquals(0, f.sends)
        f.onSend = { error("确认丢失") }
        assertTrue(runCatching { f.backend.send(task.copy(threadId = "thread"), "已提交但未知") }.isFailure)
        assertTrue(runCatching { f.backend.send(task.copy(threadId = "thread"), "不得重试") }.isFailure)
        assertEquals(1, f.sends)
        f.backend.release(task.id)
    }

    @Test
    fun inspectIsBoundedToFivePagesAndNeverCreatesOrSends() = runBlocking {
        val f = Fixture()
        var calls = 0
        f.rpc = { method, params, _ ->
            assertEquals("thread/turns/list", method)
            assertEquals("\"thread\"", params["threadId"].toString())
            calls++
            json("""{"data":[],"nextCursor":"page$calls"}""")
        }
        val result = f.backend.inspect(task.copy(threadId = "thread", turnId = "turn"))
        assertFalse(result.stopped)
        assertEquals(5, calls)
        assertEquals(0, f.starts + f.sends)
        assertTrue(runCatching { f.backend.inspect(task.copy(threadId = "thread")) }.isFailure)
        assertEquals(5, calls)
    }

    @Test
    fun inspectRequiresExactTurnAndFullItemsAndPinnedConnection() = runBlocking {
        val f = Fixture()
        val bound = task.copy(threadId = "thread", turnId = "turn")
        f.rpc = { _, _, _ -> json("""{"data":[{"id":"other","status":"completed","items":[]}]}""") }
        assertFalse(f.backend.inspect(bound).stopped)
        f.rpc = { _, _, _ -> json("""{"data":[{"id":"turn","status":"completed","itemsView":"summary"}]}""") }
        assertFalse(f.backend.inspect(bound).stopped)
        f.rpc = { _, _, _ -> json("""{"data":[{"id":"turn","status":"completed","items":[{"type":"agentMessage","text":"交付"}]}]}""") }
        val result = f.backend.inspect(bound)
        assertTrue(result.stopped)
        assertEquals("交付", result.text)
        f.rpc = { _, _, _ -> f.epoch++; json("""{"data":[]}""") }
        assertTrue(runCatching { f.backend.inspect(bound) }.isFailure)
    }

    @Test
    fun interruptIsNotProofOfStoppingAndUnknownReplyFails() = runBlocking {
        val f = Fixture()
        val bound = task.copy(threadId = "thread", turnId = "turn")
        f.rpc = { method, _, _ -> assertEquals("turn/interrupt", method); json("{}") }
        f.backend.interrupt(bound)
        f.rpc = { _, _, _ -> json("""{"status":"unknown"}""") }
        assertTrue(runCatching { f.backend.interrupt(bound) }.isFailure)
        f.foreground = false
        assertTrue(runCatching { f.backend.interrupt(bound) }.isFailure)
        assertEquals(0, f.starts + f.sends)
    }
}
