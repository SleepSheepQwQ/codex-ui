package dev.codexui.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCommandsApiTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    @Test
    fun compactSendsOnlyPinnedThreadAndAcceptsEmptyAcknowledgement() = runBlocking {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val api = ChatCommandsApi { method, params, timeout ->
            assertEquals(60_000L, timeout)
            calls += method to params
            json("{}")
        }
        api.compact("source")
        assertEquals(listOf("thread/compact/start" to json("""{"threadId":"source"}""")), calls)
    }

    @Test
    fun forkUsesFixedProtocolWithExplicitModelAndEffortButNeverStartsTurnOrResumes() = runBlocking {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val api = ChatCommandsApi { method, params, timeout ->
            assertEquals(60_000L, timeout)
            calls += method to params
            json("""{
                "thread":{"id":"forked","name":"分支","preview":"原会话内容","updatedAt":42},
                "cwd":"/workspace","model":"chosen-model","reasoningEffort":"high"
            }""")
        }
        val result = api.fork("source", "chosen-model", "high")
        assertEquals("forked", result.id)
        assertEquals("分支", result.name)
        assertEquals("原会话内容", result.preview)
        assertEquals("/workspace", result.cwd)
        assertEquals(42L, result.updatedAt)
        assertEquals(listOf("thread/fork" to json("""{
            "threadId":"source","excludeTurns":true,"deferGoalContinuation":true,
            "model":"chosen-model","config":{"model_reasoning_effort":"high"}
        }""")), calls)
    }

    @Test
    fun forkWithoutOverridesKeepsSavedConfigurationAndUsesThreadCwd() = runBlocking {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val api = ChatCommandsApi { method, params, _ ->
            calls += method to params
            json("""{"thread":{"id":"forked","environments":[{"cwd":"/source"}]},"cwd":"/fallback"}""")
        }
        assertEquals("/source", api.fork("source").cwd)
        assertEquals(listOf("thread/fork" to json("""{
            "threadId":"source","excludeTurns":true,"deferGoalContinuation":true
        }""")), calls)
    }

    @Test
    fun rejectsMissingThreadAndBlankOverridesBeforeRpc() = runBlocking {
        var calls = 0
        val api = ChatCommandsApi { _, _, _ -> calls++; json("{}") }
        assertTrue(runCatching { api.compact("") }.isFailure)
        assertTrue(runCatching { api.compact("  ") }.isFailure)
        assertTrue(runCatching { api.fork("") }.isFailure)
        assertTrue(runCatching { api.fork("source", model = " ") }.isFailure)
        assertTrue(runCatching { api.fork("source", effort = " ") }.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun rejectsUnconfirmedCompactAcknowledgementsWithoutReplay() = runBlocking {
        for (reply in listOf("null", "[]", "true", """{"accepted":true}""")) {
            val methods = mutableListOf<String>()
            val api = ChatCommandsApi { method, _, _ -> methods += method; json(reply) }
            val error = runCatching { api.compact("source") }.exceptionOrNull()!!
            assertTrue(error.message!!.contains("可能已执行"))
            assertTrue(error.message!!.contains("不会自动重试"))
            assertEquals(listOf("thread/compact/start"), methods)
        }
    }

    @Test
    fun forkRequiresDifferentNonblankStringIdAndNeverTriesToRecoverUnknownResult() = runBlocking {
        for (reply in listOf(
            "null", "[]", "{}", """{"thread":null}""", """{"thread":{}}""",
            """{"thread":{"id":""}}""", """{"thread":{"id":" "}}""",
            """{"thread":{"id":123}}""", """{"thread":{"id":"source"}}""",
        )) {
            val methods = mutableListOf<String>()
            val api = ChatCommandsApi { method, _, _ -> methods += method; json(reply) }
            val error = runCatching { api.fork("source") }.exceptionOrNull()!!
            assertTrue(error.message!!.contains("可能已执行"))
            assertTrue(error.message!!.contains("不会自动重试"))
            assertEquals(listOf("thread/fork"), methods)
        }
    }

    @Test
    fun transportErrorsPreserveCauseAndNeverReplayEitherMutation() = runBlocking {
        for (fork in listOf(false, true)) {
            for (message in listOf("-32601 Method not found", "connection closed", "timeout")) {
                val original = IllegalStateException(message)
                val methods = mutableListOf<String>()
                val api = ChatCommandsApi { method, _, _ -> methods += method; throw original }
                val error = runCatching {
                    if (fork) api.fork("source") else api.compact("source")
                }.exceptionOrNull()!!
                assertSame(original, error.cause)
                assertTrue(error.message!!.contains(message))
                assertTrue(error.message!!.contains("可能已执行"))
                assertTrue(error.message!!.contains("不会自动重试"))
                assertEquals(listOf(if (fork) "thread/fork" else "thread/compact/start"), methods)
            }
        }
    }

    @Test
    fun coroutineCancellationPropagatesUnchangedWithoutReplay() = runBlocking {
        for (fork in listOf(false, true)) {
            var calls = 0
            val cancelled = CancellationException("cancelled")
            val api = ChatCommandsApi { _, _, _ -> calls++; throw cancelled }
            val error = runCatching {
                if (fork) api.fork("source") else api.compact("source")
            }.exceptionOrNull()
            assertSame(cancelled, error)
            assertEquals(1, calls)
        }
    }
}
