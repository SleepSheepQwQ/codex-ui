package dev.codexui.state

import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.threadSummary
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 固定 codex-cli 0.180.0 命令协议。只操作显式指定的会话，不隐式新建、恢复会话或发送回合。
 * fork 继承原会话的权限与指令；仅覆盖调用方明确传入的模型/推理强度，并延后目标自动续跑。
 * 修改请求即使报错也可能已执行，绝不自动重试。调用方负责恢复返回的新会话并读取历史。
 */
internal class ChatCommandsApi(private val rpc: suspend (String, JsonObject, Long) -> JsonElement?) {
    suspend fun compact(threadId: String) {
        val method = "thread/compact/start"
        val reply = request(method, threadId)
        check(reply.isEmpty()) { unknown(method) }
    }

    suspend fun fork(threadId: String, model: String? = null, effort: String? = null): ThreadSummary {
        require(model == null || model.isNotBlank()) { "模型不能为空" }
        require(effort == null || effort.isNotBlank()) { "推理强度不能为空" }
        val method = "thread/fork"
        val reply = request(method, threadId) {
            put("excludeTurns", true)
            put("deferGoalContinuation", true)
            model?.let { put("model", it) }
            effort?.let { put("config", buildJsonObject { put("model_reasoning_effort", it) }) }
        }
        val thread = reply["thread"] as? JsonObject ?: error(unknown(method))
        val id = thread.text("id")
        check(!id.isNullOrBlank() && id != threadId) { unknown(method) }
        return thread.threadSummary().let { summary ->
            summary.copy(cwd = summary.cwd ?: reply.text("cwd")?.takeIf { it.isNotBlank() })
        }
    }

    private suspend fun request(
        method: String,
        threadId: String,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ): JsonObject {
        require(threadId.isNotBlank()) { "尚未选择会话，不能执行命令" }
        val result = try {
            rpc(method, buildJsonObject {
                put("threadId", threadId)
                extra()
            }, 60_000)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalStateException(
                "${unknown(method)}：${failure.message ?: failure.javaClass.simpleName}",
                failure,
            )
        }
        return result as? JsonObject ?: error(unknown(method))
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun unknown(method: String) = "$method 结果未确认，操作可能已执行；请核对会话，不会自动重试"
}
