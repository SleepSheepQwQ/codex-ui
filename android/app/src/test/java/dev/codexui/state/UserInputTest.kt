package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ServerRequest
import dev.codexui.domain.USER_INPUT
import dev.codexui.domain.answerResult
import dev.codexui.domain.questions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UserInputTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private val request = ServerRequest(JsonPrimitive("1"), USER_INPUT, obj("""
        {"threadId":"t","questions":[
          {"id":"a","question":"Choose","options":[{"label":"A","description":"first"},{"label":"B"}]},
          {"id":"b","question":"Text","options":null,"isSecret":true}
        ]}
    """))

    @Test
    fun validatesAllQuestionsAndPreservesSecretWhitespace() {
        assertTrue(request.questions()[1].secret)
        assertNull(request.answerResult(mapOf("a" to "A")))
        assertNull(request.answerResult(mapOf("a" to "not listed", "b" to "x")))
        val actual = request.answerResult(mapOf("a" to "B", "b" to " x ", "extra" to "ignored"))
        assertEquals(obj("""{"answers":{"a":{"answers":["B"]},"b":{"answers":[" x "]}}}"""), actual)
    }

    @Test
    fun rejectsOtherMethodsAndDuplicateQuestionIds() {
        assertTrue(request.copy(method = "unexpected").questions().isEmpty())
        val duplicate = obj("""{"questions":[{"id":"a","question":"X"},{"id":"a","question":"Y"}]}""")
        assertTrue(request.copy(params = duplicate).questions().isEmpty())
    }

    @Test
    fun resolvesOnlyExactIdEvenFromAnotherThread() {
        val action = CodexAction.RequestReceived(request)
        val first = CodexReducer.reduce(ConversationState(threadId = "other"), action)
        val replayed = CodexReducer.reduce(first, action)
        assertEquals(1, replayed.requests.size)
        val numeric = request.copy(id = JsonPrimitive(1))
        val both = CodexReducer.reduce(replayed, CodexAction.RequestReceived(numeric))
        val note = CodexEvent("serverRequest/resolved", obj("""{"requestId":"1","threadId":"t"}"""))
        val result = CodexReducer.reduce(both, CodexAction.Notification(note))
        assertEquals(listOf(numeric), result.requests)
        assertTrue(CodexReducer.reduce(result, CodexAction.ConnectionLost("exit")).requests.isEmpty())
    }
}
