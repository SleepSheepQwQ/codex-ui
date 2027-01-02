package dev.codexui.state

import dev.codexui.domain.ConversationState
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.string
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatApiTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    @Test
    fun tierCommandsUseBoundedUniqueNamesRatherThanWireIds() = runBlocking {
        val api = ChatApi { _, _, _ ->
            json("""{"data":[{"model":"m","serviceTiers":[{"id":"priority","name":"Fast"},
                {"name":"FAST"},{"name":"bad/name"},{"name":false},{"name":"two words"},null,
                {"name":"${"x".repeat(65)}"},{"name":"ultra-fast"}]}]}""")
        }
        assertEquals(listOf("fast", "ultra-fast"), api.models().single().serviceTierNames)
    }

    @Test
    fun usesTheWireModelAcrossPagesAndKeepsOnlySupportedEfforts() = runBlocking {
        val api = ChatApi { method, params, _ ->
            assertEquals("model/list", method)
            when (params.string("cursor")) {
                null -> json("""{"data":[{"model":"a"}],"nextCursor":"two"}""")
                "two" -> json("""{"data":[{"model":"a"},{"id":"alias","model":"b",
                    "defaultReasoningEffort":"low","supportedReasoningEfforts":[{"reasoningEffort":"high"}]}]}""")
                else -> error("unexpected cursor")
            }
        }
        val models = api.models()
        assertEquals(listOf("a", "b"), models.map { it.id })
        assertEquals(listOf("high"), models.last().supportedEfforts)
        assertNull(models.last().defaultEffort)
    }

    @Test
    fun stopsOnCursorCyclesAndRejectsWrongHistory() = runBlocking {
        var calls = 0
        val cycle = ChatApi { _, _, _ ->
            val cursor = listOf("a", "b", "a")[calls++]
            json("""{"data":[],"nextCursor":"$cursor"}""")
        }
        assertTrue(runCatching { cycle.models() }.exceptionOrNull() is IllegalStateException)
        assertEquals(3, calls)
        val invalid = ChatApi { method, _, _ ->
            when (method) {
                "thread/read" -> json("""{"thread":{"id":"other"}}""")
                "thread/turns/list" -> json("""{"data":[{"id":"r","itemsView":"summary","items":[]}]}""")
                "thread/items/list" -> json("""{"data":[{"turnId":"wrong","item":{"id":"i"}}]}""")
                else -> throw AssertionError(method)
            }
        }
        assertTrue(runCatching { invalid.open("t", true) }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { invalid.history("t", null) }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun neverStartsANewTurnOnAnUnconfirmedSteer() = runBlocking {
        val methods = mutableListOf<String>()
        val api = ChatApi { method, _, _ ->
            methods += method
            json("""{"turnId":"other"}""")
        }
        val state = ConversationState(threadId = "t", busy = true)
        assertTrue(runCatching { api.send(state, "message") }.isFailure)
        assertTrue(runCatching { api.send(state.copy(turnId = "active"), "message") }.isFailure)
        assertEquals(listOf("turn/steer"), methods)
    }

    @Test
    fun threadMutationsUseThePinnedIdAndRequireAnEmptySuccess() = runBlocking {
        val calls = mutableListOf<Pair<String, String?>>()
        val api = ChatApi { method, params, _ ->
            calls += method to params.string("threadId")
            json("{}")
        }
        api.removeThread("thread-1", ThreadOperation.ARCHIVE)
        api.removeThread("thread-1", ThreadOperation.DELETE)
        assertEquals(
            listOf(
                "thread/archive" to "thread-1",
                "thread/delete" to "thread-1",
            ),
            calls,
        )

        val unknown = ChatApi { _, _, _ -> json("""{"status":"ok"}""") }
        assertTrue(runCatching {
            unknown.removeThread("thread-1", ThreadOperation.DELETE)
        }.isFailure)
    }
}
