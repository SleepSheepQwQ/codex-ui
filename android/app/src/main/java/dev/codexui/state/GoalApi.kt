package dev.codexui.state

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal data class ThreadGoal(
    val threadId: String,
    val objective: String,
    val status: String,
    val tokenBudget: Long?,
    val tokensUsed: Long,
    val timeUsedSeconds: Long,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * Fixed codex-cli 0.180.0 goal protocol. Never creates/resumes a thread, starts a turn,
 * changes approvals, or retries a mutation. The server itself may run an active goal;
 * callers must obtain explicit user confirmation before set/resume.
 */
internal class GoalApi(private val rpc: suspend (String, JsonObject, Long) -> JsonElement?) {
    suspend fun get(threadId: String): ThreadGoal? {
        val reply = request("thread/goal/get", threadId)
        // goal is optional in ThreadGoalGetResponse, as well as explicitly nullable.
        return when (val goal = reply["goal"]) {
            null, JsonNull -> null
            else -> parseGoal(threadId, goal)
        }
    }

    suspend fun set(threadId: String, objective: String): ThreadGoal {
        require(objective.isNotBlank()) { "目标内容不能为空" }
        return mutate(threadId, "active", objective)
    }

    suspend fun pause(threadId: String): ThreadGoal = mutate(threadId, "paused")

    suspend fun resume(threadId: String): ThreadGoal = mutate(threadId, "active")

    suspend fun clear(threadId: String): Boolean {
        val reply = request("thread/goal/clear", threadId, mutation = true)
        val value = reply["cleared"] as? JsonPrimitive
        return value?.takeUnless { it.isString }?.booleanOrNull
            ?: error("thread/goal/clear 响应缺少有效的 cleared 布尔值，请核对目标；不会自动重试")
    }

    private suspend fun mutate(threadId: String, status: String, objective: String? = null): ThreadGoal {
        val reply = request("thread/goal/set", threadId, mutation = true) {
            put("status", status)
            objective?.let { put("objective", it) }
        }
        val goal = parseGoal(threadId, reply["goal"])
        check(goal.status == status) { "thread/goal/set 返回的目标状态不匹配，请核对目标；不会自动重试" }
        if (objective != null) {
            // Preserve the request verbatim; 0.180.0 may trim its stored response.
            check(goal.objective == objective || goal.objective == objective.trim()) {
                "thread/goal/set 返回的目标内容不匹配，请核对目标；不会自动重试"
            }
        }
        return goal
    }

    private suspend fun request(
        method: String,
        threadId: String,
        mutation: Boolean = false,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ): JsonObject {
        require(threadId.isNotBlank()) { "尚未选择会话，不能操作目标" }
        val params = buildJsonObject {
            put("threadId", threadId)
            if (mutation) put("origin", "user")
            extra()
        }
        val result = try {
            rpc(method, params, 30_000)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalStateException(
                "$method 失败（可能未启用或不支持目标协议）：${failure.message ?: failure.javaClass.simpleName}；不会自动重试，请核对目标",
                failure,
            )
        }
        return result as? JsonObject
            ?: error("$method 响应格式错误，请核对目标；不会自动重试")
    }

    companion object {
        private val statuses = setOf("active", "paused", "blocked", "usageLimited", "budgetLimited", "complete")

        /** The caller pins the expected thread before accepting a notification. */
        fun updated(threadId: String, params: JsonObject): ThreadGoal {
            requireThread(threadId, params)
            when (val turn = params["turnId"]) {
                null, JsonNull -> Unit
                else -> check(turn is JsonPrimitive && turn.isString) { "目标通知 turnId 格式错误" }
            }
            return parseGoal(threadId, params["goal"])
        }

        fun cleared(threadId: String, params: JsonObject) {
            requireThread(threadId, params)
        }

        private fun requireThread(threadId: String, obj: JsonObject) {
            require(threadId.isNotBlank()) { "尚未选择会话，不能操作目标" }
            check(obj.text("threadId") == threadId) { "目标响应的会话 ID 不匹配" }
        }

        private fun parseGoal(threadId: String, value: JsonElement?): ThreadGoal {
            val obj = value as? JsonObject ?: error("目标响应缺少有效的 goal 对象，请核对目标")
            requireThread(threadId, obj)
            val objective = obj.text("objective")?.takeIf { it.isNotBlank() }
                ?: error("目标响应缺少有效的 objective")
            val status = obj.text("status")?.takeIf { it in statuses }
                ?: error("目标响应包含未知或无效的 status")
            val budget = when (val raw = obj["tokenBudget"]) {
                null, JsonNull -> null
                else -> raw.integer("tokenBudget").also { check(it >= 0) { "目标 tokenBudget 不能为负数" } }
            }
            return ThreadGoal(
                threadId = threadId,
                objective = objective,
                status = status,
                tokenBudget = budget,
                tokensUsed = obj.nonnegative("tokensUsed"),
                timeUsedSeconds = obj.nonnegative("timeUsedSeconds"),
                createdAt = obj.getValueOrError("createdAt").integer("createdAt"),
                updatedAt = obj.getValueOrError("updatedAt").integer("updatedAt"),
            )
        }

        private fun JsonObject.text(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.getValueOrError(key: String): JsonElement =
            this[key] ?: error("目标响应缺少 $key")

        private fun JsonObject.nonnegative(key: String): Long =
            getValueOrError(key).integer(key).also { check(it >= 0) { "目标 $key 不能为负数" } }

        private fun JsonElement.integer(key: String): Long =
            (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                ?: error("目标响应 $key 必须是 int64 整数")
    }
}
