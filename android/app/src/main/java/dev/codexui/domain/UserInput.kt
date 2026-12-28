package dev.codexui.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val USER_INPUT = "item/tool/requestUserInput"
const val COMMAND_APPROVAL = "item/commandExecution/requestApproval"
const val FILE_APPROVAL = "item/fileChange/requestApproval"
val approvalMethods = setOf(COMMAND_APPROVAL, FILE_APPROVAL)

internal val ServerRequest.blocking: Boolean
    get() = method != USER_INPUT || params["isBlocking"] != JsonPrimitive(false)

internal fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

private fun JsonObject.flag(key: String): Boolean? {
    val value = this[key] ?: return false
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
}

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
    val rows = params["questions"] as? JsonArray ?: return emptyList()
    val questions = rows.map { row ->
        val raw = row as? JsonObject ?: return emptyList()
        val options = linkedMapOf<String, String?>()
        val choices = when (val value = raw["options"]) {
            null, JsonNull -> emptyList()
            is JsonArray -> value
            else -> return emptyList()
        }
        for (choice in choices) {
            val option = choice as? JsonObject ?: return emptyList()
            val label = option.text("label") ?: return emptyList()
            if (label in options) return emptyList()
            options[label] = option.text("description")
        }
        val other = raw.flag("isOther") ?: return emptyList()
        Question(
            id = raw.text("id") ?: return emptyList(),
            header = raw.text("header"),
            text = raw.text("question") ?: return emptyList(),
            secret = raw.flag("isSecret") ?: return emptyList(),
            allowText = options.isEmpty() || other,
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
