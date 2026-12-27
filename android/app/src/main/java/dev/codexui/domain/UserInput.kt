package dev.codexui.domain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val USER_INPUT = "item/tool/requestUserInput"
val approvalMethods = setOf("item/commandExecution/requestApproval", "item/fileChange/requestApproval")

data class Question(
    val id: String,
    val header: String?,
    val text: String,
    val secret: Boolean,
    val allowText: Boolean,
    val options: Map<String, String?>,
)

fun ServerRequest.questions(): List<Question> {
    if (method != USER_INPUT) return emptyList()
    val questions = params.objects("questions").map { raw ->
        val options = raw.objects("options").associate {
            (it.string("label") ?: return emptyList()) to it.string("description")
        }
        Question(
            id = raw.string("id") ?: return emptyList(),
            header = raw.string("header"),
            text = raw.string("question") ?: return emptyList(),
            secret = (raw["isSecret"] as? JsonPrimitive)?.booleanOrNull == true,
            allowText = options.isEmpty() || (raw["isOther"] as? JsonPrimitive)?.booleanOrNull == true,
            options = options,
        )
    }
    return questions.takeIf { it.distinctBy(Question::id).size == it.size }.orEmpty()
}

fun ServerRequest.answerResult(answers: Map<String, String>): JsonObject? {
    val questions = questions()
    if (questions.isEmpty()) return null
    val validated = questions.associate { question ->
        val answer = answers[question.id]?.takeIf { it.isNotBlank() } ?: return null
        if (!question.allowText && answer !in question.options) return null
        question.id to buildJsonObject {
            put("answers", buildJsonArray { add(JsonPrimitive(answer)) })
        }
    }
    return buildJsonObject { put("answers", JsonObject(validated)) }
}
