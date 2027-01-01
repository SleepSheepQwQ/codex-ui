package dev.codexui.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalApiTest {
    private fun json(text: String) = Json.parseToJsonElement(text)
    private fun goal(status: String = "active", threadId: String = "thread-1") = """{
        "threadId":"$threadId","objective":"完成测试","status":"$status",
        "tokenBudget":null,"tokensUsed":12,"timeUsedSeconds":3,"createdAt":100,"updatedAt":101
    }"""

    @Test
    fun fixedMethodsSendOnlyExplicitUserGoalRequests() = runBlocking {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val api = GoalApi { method, params, timeout ->
            assertEquals(30_000L, timeout)
            calls += method to params
            when (method) {
                "thread/goal/get" -> json("""{"goal":${goal()}}""")
                "thread/goal/set" -> {
                    val status = params["status"].toString().trim('"')
                    json("""{"goal":${goal(status)}}""")
                }
                "thread/goal/clear" -> json("""{"cleared":true}""")
                else -> throw AssertionError(method)
            }
        }
        assertEquals("thread-1", api.get("thread-1")?.threadId)
        assertEquals("active", api.set("thread-1", "  完成测试  ").status)
        assertEquals("paused", api.pause("thread-1").status)
        assertEquals("active", api.resume("thread-1").status)
        assertTrue(api.clear("thread-1"))
        assertEquals(
            listOf(
                "thread/goal/get" to json("""{"threadId":"thread-1"}"""),
                "thread/goal/set" to json("""{"threadId":"thread-1","origin":"user","status":"active","objective":"  完成测试  "}"""),
                "thread/goal/set" to json("""{"threadId":"thread-1","origin":"user","status":"paused"}"""),
                "thread/goal/set" to json("""{"threadId":"thread-1","origin":"user","status":"active"}"""),
                "thread/goal/clear" to json("""{"threadId":"thread-1","origin":"user"}"""),
            ),
            calls,
        )
    }

    @Test
    fun setPreservesWhitespaceMultilineAndCrLfOnTheWire() = runBlocking {
        val objective = " \t\r\n第一行  \r\n\r\n  第二行\n第三行\r\n \t"
        for (returned in listOf(objective, objective.trim())) {
            var calls = 0
            val api = GoalApi { method, params, _ ->
                calls++
                assertEquals("thread/goal/set", method)
                assertEquals(JsonPrimitive(objective), params["objective"])
                val response = goal().replace("\"完成测试\"", JsonPrimitive(returned).toString())
                json("""{"goal":$response}""")
            }
            assertEquals(returned, api.set("thread-1", objective).objective)
            assertEquals(1, calls)
        }
        val changedInternalWhitespace = goal().replace(
            "\"完成测试\"",
            JsonPrimitive(objective.trim().replace("\r\n", "\n")).toString(),
        )
        val api = GoalApi { _, _, _ -> json("""{"goal":$changedInternalWhitespace}""") }
        assertTrue(runCatching { api.set("thread-1", objective) }.isFailure)
    }

    @Test
    fun emptyGetAndNoOpClearAreValidButMutationRequiresGoal() = runBlocking {
        for (reply in listOf("""{"goal":null}""", "{}")) {
            val api = GoalApi { _, _, _ -> json(reply) }
            assertNull(api.get("thread-1"))
            assertTrue(runCatching { api.pause("thread-1") }.isFailure)
        }
        assertEquals(false, GoalApi { _, _, _ -> json("""{"cleared":false}""") }.clear("thread-1"))
        for (reply in listOf("{}", """{"cleared":"true"}""", "null", "[]")) {
            assertTrue(runCatching { GoalApi { _, _, _ -> json(reply) }.clear("thread-1") }.isFailure)
        }
    }

    @Test
    fun allSchemaStatusesAndInt64ValuesAreAccepted() = runBlocking {
        for (status in listOf("active", "paused", "blocked", "usageLimited", "budgetLimited", "complete")) {
            val value = goal(status).replace("\"tokenBudget\":null", "\"tokenBudget\":9223372036854775807")
            val result = GoalApi { _, _, _ -> json("""{"goal":$value}""") }.get("thread-1")!!
            assertEquals(status, result.status)
            assertEquals(Long.MAX_VALUE, result.tokenBudget)
        }
    }

    @Test
    fun rejectsCrossThreadMalformedAndUnconfirmedGoalDataWithoutRetry() = runBlocking {
        val invalid = listOf(
            goal(threadId = "another"),
            goal("futureStatus"),
            goal().replace("\"tokensUsed\":12", "\"tokensUsed\":-1"),
            goal().replace("\"tokensUsed\":12", "\"tokensUsed\":\"12\""),
            goal().replace("\"tokensUsed\":12", "\"tokensUsed\":1.5"),
            goal().replace("\"timeUsedSeconds\":3", "\"timeUsedSeconds\":9223372036854775808"),
            goal().replace("\"tokenBudget\":null", "\"tokenBudget\":-1"),
            goal().replace("\"createdAt\":100,", ""),
            goal().replace("\"objective\":\"完成测试\"", "\"objective\":4"),
        )
        for (value in invalid) {
            var calls = 0
            val api = GoalApi { _, _, _ -> calls++; json("""{"goal":$value}""") }
            assertTrue(value, runCatching { api.get("thread-1") }.isFailure)
            assertEquals(1, calls)
        }
        val unconfirmed = GoalApi { _, _, _ -> json("""{"goal":${goal("paused")}}""") }
        assertTrue(runCatching { unconfirmed.resume("thread-1") }.isFailure)
        assertTrue(runCatching { unconfirmed.set("thread-1", "其他目标") }.isFailure)
    }

    @Test
    fun rejectsMissingThreadAndObjectiveBeforeCallingRpc() = runBlocking {
        var calls = 0
        val api = GoalApi { _, _, _ -> calls++; null }
        assertTrue(runCatching { api.get("") }.isFailure)
        assertTrue(runCatching { api.set("thread-1", "  ") }.isFailure)
        assertTrue(runCatching { api.set("", "objective") }.isFailure)
        assertTrue(runCatching { api.pause("") }.isFailure)
        assertTrue(runCatching { api.resume("") }.isFailure)
        assertTrue(runCatching { api.clear("") }.isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun unsupportedDisabledAndTransportErrorsKeepCauseAndNeverReplay() = runBlocking {
        for (message in listOf("-32601 Method not found", "goals feature is disabled", "connection closed")) {
            val original = IllegalStateException(message)
            val methods = mutableListOf<String>()
            val api = GoalApi { method, _, _ -> methods += method; throw original }
            val error = runCatching { api.set("thread-1", "完成测试") }.exceptionOrNull()!!
            assertSame(original, error.cause)
            assertTrue(error.message!!.contains("thread/goal/set"))
            assertTrue(error.message!!.contains(message))
            assertTrue(error.message!!.contains("不会自动重试"))
            assertEquals(listOf("thread/goal/set"), methods)
        }
        val cancelled = CancellationException("cancelled")
        val api = GoalApi { _, _, _ -> throw cancelled }
        assertSame(cancelled, runCatching { api.get("thread-1") }.exceptionOrNull())
    }

    @Test
    fun notificationsAreValidatedAgainstPinnedThreadAtBothLevels() {
        fun obj(text: String) = json(text) as JsonObject
        assertEquals("active", GoalApi.updated("thread-1", obj("""{"threadId":"thread-1","turnId":null,"goal":${goal()}}""")).status)
        GoalApi.cleared("thread-1", obj("""{"threadId":"thread-1"}"""))
        assertTrue(runCatching { GoalApi.cleared("thread-1", obj("""{"threadId":"other"}""")) }.isFailure)
        assertTrue(runCatching {
            GoalApi.updated("thread-1", obj("""{"threadId":"other","goal":${goal()}}"""))
        }.isFailure)
        assertTrue(runCatching {
            GoalApi.updated("thread-1", obj("""{"threadId":"thread-1","goal":${goal(threadId = "other")}}"""))
        }.isFailure)
        assertTrue(runCatching {
            GoalApi.updated("thread-1", obj("""{"threadId":"thread-1","turnId":3,"goal":${goal()}}"""))
        }.isFailure)
    }
}
