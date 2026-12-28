package dev.codexui.plugin

import dev.codexui.domain.CodexEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginEventHubTest {
    @Test
    fun waitReplaysOnlyMatchingEventsEmittedBeforeRegistration() = runBlocking {
        val hub = PluginEventHub()
        hub.begin(7)
        val cursor = hub.cursor()
        hub.emit(7, event("turn/completed"), "thread-a", "turn-wrong")
        hub.emit(7, event("turn/completed"), "thread-b", "turn-b")
        hub.emit(7, event("turn/completed"), "thread-a", "turn-a")

        val result = hub.await(
            connection = 7,
            threadId = "thread-a",
            turnId = "turn-a",
            method = "turn/completed",
            afterSequence = cursor,
            timeoutMs = 100,
        )
        assertEquals("thread-a", result.threadId)
        assertEquals("turn-a", result.turnId)
    }

    @Test
    fun waitDoesNotCrossConnectionBoundaryAndCanObserveFutureEvent() = runBlocking {
        val hub = PluginEventHub()
        hub.begin(1)
        hub.emit(1, event("turn/completed"), "thread-a", "turn-a")
        val cursor = hub.cursor()
        hub.begin(2)

        val waiting = async {
            hub.await(2, "thread-a", "turn-a", "turn/completed", cursor, 1_000)
        }
        delay(10)
        hub.emit(1, event("turn/completed"), "thread-a", "turn-a")
        delay(10)
        assertTrue(!waiting.isCompleted)
        hub.emit(2, event("turn/completed"), "thread-a", "turn-a")
        assertEquals(2L, waiting.await().connection)
    }

    @Test
    fun historyIsBounded() = runBlocking {
        val hub = PluginEventHub(historyLimit = 2)
        hub.begin(3)
        val first = hub.emit(3, event("turn/completed"), "thread", "one")!!
        hub.emit(3, event("turn/completed"), "thread", "two")
        hub.emit(3, event("turn/completed"), "thread", "three")

        val failed = runCatching {
            hub.await(3, "thread", "one", "turn/completed", 0, 20)
        }
        assertTrue(failed.isFailure)
        assertTrue(first.sequence < hub.cursor())
    }

    private fun event(method: String) = CodexEvent(method, buildJsonObject {})
}
