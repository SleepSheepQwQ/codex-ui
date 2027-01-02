package dev.codexui.state

import dev.codexui.domain.ConversationState
import dev.codexui.domain.string
import dev.codexui.plugin.PluginEventHub
import dev.codexui.tasks.LocalTask
import dev.codexui.tasks.TaskBackend
import dev.codexui.tasks.TaskInspection
import dev.codexui.tasks.TaskReply
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 复用现有 thread/start、turn/start、turn/interrupt 与完成事件，不发明任务 RPC。 */
internal class TaskSessionBackend(
    private val current: () -> ConversationState,
    private val foreground: () -> Boolean,
    private val epoch: () -> Long,
    private val start: suspend (LocalTask) -> String,
    private val sendTurn: suspend (LocalTask, String) -> String,
    private val rpc: suspend (String, JsonObject, Long) -> JsonElement?,
    private val events: PluginEventHub,
) : TaskBackend {
    private data class Binding(val epoch: Long, var cursor: Long, var threadId: String? = null, var turnId: String? = null)
    private val bindings = mutableMapOf<String, Binding>()

    override fun dispatchProblem(endpoint: String): String? {
        val state = current()
        return when {
            state.endpoint != endpoint -> "当前连接与任务绑定的后端不同"
            !foreground() -> "App 不在前台，禁止新增派发"
            !state.ready -> "请先连接后端并等待当前界面操作结束"
            state.deliveryUncertain || state.resumeFailed -> "聊天连接有未核对结果，请先核对"
            state.requests.isNotEmpty() -> "有待用户处理的审批；不会替用户审批"
            else -> null
        }
    }
    private fun connected(task: LocalTask) {
        check(current().ready && current().endpoint == task.endpoint) { "请先连接任务原后端" }
    }
    override suspend fun create(task: LocalTask): String {
        dispatchProblem(task.endpoint)?.let { error(it) }
        task.model?.let { model -> check(current().models.any { it.id == model }) { "任务模型已不可用，请明确重规划；不会自动换模型" } }
        val generation = epoch()
        check(task.id !in bindings) { "任务已有本地执行身份，禁止重复创建" }
        val binding = Binding(generation, events.cursor())
        bindings[task.id] = binding
        return try {
            start(task).also {
                check(it.isNotBlank()) { "创建会话身份未知，请核对" }
                check(generation == epoch()) { "创建会话期间连接已更换，结果需核对" }
                binding.threadId = it
            }
        } catch (error: Exception) {
            bindings.remove(task.id)
            throw error
        }
    }
    override suspend fun send(task: LocalTask, prompt: String): String {
        dispatchProblem(task.endpoint)?.let { error(it) }
        val binding = checkNotNull(bindings[task.id]) { "执行身份不存在，不重放旧任务" }
        check(binding.epoch == epoch()) { "连接已变化，不重发" }
        check(binding.threadId == task.threadId && binding.turnId == null) { "会话身份不匹配或已发送，不重放" }
        // 即使调用方误重入，在途/未知发送也不可再试；只读 inspect 不依赖此绑定。
        binding.turnId = ""
        binding.cursor = events.cursor() // 必须在发送之前记游标，以接住早于 RPC 确认的完成事件。
        return sendTurn(task, prompt).also {
            check(it.isNotBlank()) { "发送回合身份未知，请核对" }
            check(binding.epoch == epoch()) { "发送期间连接已变更" }
            binding.turnId = it
        }
    }
    override suspend fun await(task: LocalTask): TaskReply {
        val binding = checkNotNull(bindings[task.id])
        check(binding.threadId == task.threadId && binding.turnId == task.turnId && !binding.turnId.isNullOrBlank()) { "等待回合与派发身份不匹配" }
        return try {
            val record = events.await(binding.epoch, checkNotNull(task.threadId), checkNotNull(task.turnId),
                "turn/completed", binding.cursor, 300_000)
            val turn = record.event.params["turn"] as? JsonObject
            TaskReply(turn?.string("status") ?: "unknown", record.lastAgentText)
        } finally { bindings.remove(task.id) }
    }
    override fun release(taskId: String) { bindings.remove(taskId) }
    override suspend fun interrupt(task: LocalTask) {
        connected(task)
        check(foreground()) { "请回到前台明确中断" }
        val generation = epoch()
        val result = rpc("turn/interrupt", buildJsonObject {
            put("threadId", checkNotNull(task.threadId)); put("turnId", checkNotNull(task.turnId))
        }, 15_000)
        check(generation == epoch()) { "中断期间连接已变化，请核对" }
        check(result is JsonObject && result.isEmpty()) { "中断响应未知，请核对" }
    }
    override suspend fun inspect(task: LocalTask): TaskInspection {
        connected(task)
        val threadId = checkNotNull(task.threadId) { "会话身份未知" }
        val turnId = checkNotNull(task.turnId) { "发送未确认回合 ID；请人工核对旧会话，不能仅凭历史为空证明已停" }
        val generation = epoch()
        // 只读指定任务的指定回合；找不到、仍在运行或未知状态都不证明旧执行者已经停止。
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        repeat(5) {
            // 不复用会拉取所有摘要条目分页的 UI history；核对操作有明确的请求上限。
            val page = rpc("thread/turns/list", buildJsonObject {
                put("threadId", threadId); put("limit", 20)
                put("sortDirection", "desc"); put("itemsView", "full")
                cursor?.let { put("cursor", it) }
            }, 30_000) as? JsonObject ?: error("核对历史返回格式无效")
            check(generation == epoch()) { "核对期间连接已变化" }
            connected(task)
            val rows = page["data"] as? JsonArray ?: error("核对历史缺少分页数据")
            check(rows.size <= 20) { "核对历史超过请求上限" }
            val turn = rows.map { it as? JsonObject ?: error("回合格式无效") }.singleOrNull { it.string("id") == turnId }
            if (turn != null) {
                val status = turn.string("status")
                if (turn.string("itemsView") in setOf("summary", "notLoaded")) return TaskInspection(false, status, null)
                val reply = (turn["items"] as? JsonArray).orEmpty().mapNotNull {
                    (it as? JsonObject)?.takeIf { row -> row.string("type") == "agentMessage" }?.string("text")
                }.joinToString("\n").takeIf { it.isNotBlank() }
                return TaskInspection(status in setOf("completed", "failed", "interrupted"), status, reply)
            }
            cursor = when (val next = page["nextCursor"]) {
                null, JsonNull -> return TaskInspection(false, null, null)
                else -> (next as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                    ?: error("核对历史游标无效")
            }
            check(seen.add(checkNotNull(cursor))) { "核对历史游标重复" }
        }
        return TaskInspection(false, null, null)
    }
}
