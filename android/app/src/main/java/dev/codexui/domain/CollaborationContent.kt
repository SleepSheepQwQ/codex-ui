package dev.codexui.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class CollaborationAgentState(val status: String?, val message: String? = null)

data class CollaborationTarget(val threadId: String, val status: String? = null, val message: String? = null)

/** Only protocol-supplied thread IDs are targets; agent paths are display labels, never IDs. */
data class CollaborationDetails(
    val type: String,
    val tool: String? = null,
    val kind: String? = null,
    val status: String? = null,
    val senderThreadId: String? = null,
    val receiverThreadIds: List<String> = emptyList(),
    val agentsStates: Map<String, CollaborationAgentState> = emptyMap(),
    val agentThreadId: String? = null,
    val agentPath: String? = null,
    val prompt: String? = null,
    val model: String? = null,
    val reasoningEffort: String? = null,
    // Field names only, not unbounded payloads. Missing fields can be repaired by a later snapshot.
    internal val problems: Set<String> = emptySet(),
) {
    val targets: List<CollaborationTarget>
        get() = if (type == "subAgentActivity") {
            listOfNotNull(agentThreadId?.let { CollaborationTarget(it) })
        } else {
            (receiverThreadIds + agentsStates.keys).distinct().take(MAX_COLLAB_TARGETS).map { id ->
                CollaborationTarget(id, agentsStates[id]?.status, agentsStates[id]?.message)
            }
        }

    /** Fail closed on malformed, unknown, truncated, or incomplete data, including sparse first events. */
    val navigationAllowed: Boolean
        get() = problems.isEmpty() && targets.isNotEmpty() && targets.all { trustedCollaborationId(it.threadId) } &&
            summary.length <= MAX_COLLAB_SUMMARY &&
            when (type) {
                "subAgentActivity" -> kind in ACTIVITY_LABELS
                "collabAgentToolCall" -> tool in TOOL_LABELS
                else -> false
            }

    val summary: String
        get() = buildString {
            append(if (type == "subAgentActivity") ACTIVITY_LABELS[kind] ?: "子代理活动（${kind ?: "未知"}）"
                else TOOL_LABELS[tool] ?: "子代理协作（${tool ?: "未知"}）")
            status?.let { append(" · ").append(STATUS_LABELS[it] ?: it) }
            agentPath?.let { append("\n代理：").append(it) }
            senderThreadId?.let { append("\n发起会话：").append(it) }
            targets.forEach { target ->
                append("\n子会话：").append(target.threadId)
                target.status?.let { append(" · ").append(STATUS_LABELS[it] ?: it) }
                target.message?.let { append("\n").append(it) }
            }
            model?.let { append("\n模型：").append(it) }
            reasoningEffort?.let { append("\n推理强度：").append(it) }
            prompt?.let { append("\n任务：").append(it) }
            if (problems.isNotEmpty()) append("\n部分协作数据缺失、格式异常或已截断，未启用会话跳转。")
        }.let { if (it.length <= MAX_COLLAB_SUMMARY) it else it.take(MAX_COLLAB_SUMMARY) + "\n[内容已截断]" }
}

private val TOOL_LABELS = mapOf(
    "spawnAgent" to "创建子代理", "sendInput" to "发送子代理输入", "resumeAgent" to "恢复子代理",
    "wait" to "等待子代理", "closeAgent" to "关闭子代理", "sendMessage" to "发送子代理消息",
    "followupTask" to "追加子代理任务", "interruptAgent" to "中断子代理", "listAgents" to "列出子代理",
)
private val ACTIVITY_LABELS = mapOf(
    "started" to "子代理已启动", "interacted" to "子代理交互", "interrupted" to "子代理已中断",
    "completed" to "子代理已完成",
)
private val STATUS_LABELS = mapOf(
    "inProgress" to "进行中", "pendingInit" to "等待初始化", "running" to "运行中",
    "completed" to "已完成", "failed" to "失败", "interrupted" to "已中断", "errored" to "出错",
    "shutdown" to "已关闭", "notFound" to "未找到",
)
private val CALL_STATUSES = setOf("inProgress", "completed", "failed", "interrupted")
private val AGENT_STATUSES = setOf("pendingInit", "running", "interrupted", "completed", "errored", "shutdown", "notFound")
internal const val MAX_COLLAB_TARGETS = 32
private const val MAX_COLLAB_TEXT = 2_000
private const val MAX_COLLAB_ID = 128
private const val MAX_COLLAB_SUMMARY = 20_000
private val SAFE_THREAD_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
private fun trustedCollaborationId(value: String) = SAFE_THREAD_ID.matches(value)

/** The v0.180 schema defines these two item types, not the older guessed `collabToolCall` alias. */
internal fun JsonObject.collaborationDetails(type: String, previous: CollaborationDetails?): CollaborationDetails? {
    if (type != "collabAgentToolCall" && type != "subAgentActivity") return null
    val old = previous?.takeIf { it.type == type }
    val problems = old?.problems.orEmpty().toMutableSet()
    if (containsKey("type")) {
        val value = this["type"] as? JsonPrimitive
        if (value?.isString != true || value.content != type) problems.add("type") else problems.remove("type")
    }
    fun text(name: String, fallback: String?, required: Boolean = false, limit: Int = MAX_COLLAB_TEXT): String? {
        if (!containsKey(name)) {
            if (required && fallback == null) problems.add(name)
            return fallback
        }
        problems.remove(name)
        val value = this[name]
        if (value == JsonNull && !required) return null
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            problems.add(name)
            return null
        }
        val raw = primitive.content
        if ((required && raw.isBlank()) || raw.length > limit) problems.add(name)
        return if (raw.length <= limit) raw else raw.take(limit) + "[已截断]"
    }
    fun id(name: String, fallback: String?): String? = text(name, fallback, true, MAX_COLLAB_ID)?.also {
        if (!trustedCollaborationId(it)) problems.add(name)
    }
    val model = text("model", old?.model)
    val effort = text("reasoningEffort", old?.reasoningEffort)
    if (type == "subAgentActivity") {
        val kind = text("kind", old?.kind, true)
        if (kind !in ACTIVITY_LABELS) problems.add("kind")
        return CollaborationDetails(
            type = type, kind = kind, agentThreadId = id("agentThreadId", old?.agentThreadId),
            agentPath = text("agentPath", old?.agentPath, true), model = model, reasoningEffort = effort,
            problems = problems,
        )
    }
    val tool = text("tool", old?.tool, true)
    if (tool !in TOOL_LABELS) problems.add("tool")
    val status = text("status", old?.status, true)
    if (status !in CALL_STATUSES) problems.add("status")
    val sender = id("senderThreadId", old?.senderThreadId)
    val prompt = text("prompt", old?.prompt)
    val receivers = if (!containsKey("receiverThreadIds")) {
        if (old == null) problems.add("receiverThreadIds")
        old?.receiverThreadIds.orEmpty()
    } else {
        problems.remove("receiverThreadIds")
        val array = this["receiverThreadIds"] as? JsonArray
        if (array == null || array.size > MAX_COLLAB_TARGETS) problems.add("receiverThreadIds")
        array.orEmpty().take(MAX_COLLAB_TARGETS).mapNotNull { value ->
            val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (raw == null || !trustedCollaborationId(raw)) problems.add("receiverThreadIds")
            raw?.take(MAX_COLLAB_ID)
        }
    }
    val states = if (!containsKey("agentsStates")) {
        if (old == null) problems.add("agentsStates")
        old?.agentsStates.orEmpty()
    } else {
        problems.remove("agentsStates")
        val obj = this["agentsStates"] as? JsonObject
        if (obj == null || obj.size > MAX_COLLAB_TARGETS) problems.add("agentsStates")
        obj.orEmpty().entries.take(MAX_COLLAB_TARGETS).associate { (key, value) ->
            if (!trustedCollaborationId(key)) problems.add("agentsStates")
            val state = value as? JsonObject
            val stateStatus = (state?.get("status") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val messageValue = state?.get("message")
            val message = (messageValue as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (state == null || stateStatus !in AGENT_STATUSES ||
                (messageValue != null && messageValue != JsonNull && message == null) ||
                (message?.length ?: 0) > MAX_COLLAB_TEXT || (stateStatus?.length ?: 0) > MAX_COLLAB_TEXT
            ) problems.add("agentsStates")
            key.take(MAX_COLLAB_ID) to CollaborationAgentState(
                stateStatus?.take(MAX_COLLAB_TEXT),
                message?.let { if (it.length <= MAX_COLLAB_TEXT) it else it.take(MAX_COLLAB_TEXT) + "[已截断]" },
            )
        }
    }
    if ((receivers + states.keys).distinct().size > MAX_COLLAB_TARGETS) problems.add("targets")
    else problems.remove("targets")
    return CollaborationDetails(
        type = type, tool = tool, status = status, senderThreadId = sender,
        receiverThreadIds = receivers, agentsStates = states, prompt = prompt, model = model,
        reasoningEffort = effort, problems = problems,
    )
}
