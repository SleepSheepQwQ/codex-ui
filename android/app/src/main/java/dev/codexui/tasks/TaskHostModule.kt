package dev.codexui.tasks

import dev.codexui.host.HostAction
import dev.codexui.host.HostContribution
import dev.codexui.host.HostModule
import dev.codexui.host.HostRuntimeException
import dev.codexui.host.HostService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** 领域模块不监听网络；内存、MCP 和后续脚本适配器调用同一提供者。 */
fun taskHostModule(controller: TaskBoardController, dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate): HostModule {
    fun schema(text: String) = Json.parseToJsonElement(text) as JsonObject
    val read = HostAction("read", "读取宿主授权任务子树的原要求、验收和状态，不获取其他任务或聊天历史。",
        schema("""{"type":"object","properties":{},"additionalProperties":false}"""))
    val propose = HostAction("propose", "向宿主提交任务拆解草案。只保存方案，必须经用户接纳；不创建工人或执行任务。",
        schema("""{"type":"object","properties":{"expectedRevision":{"type":"integer","minimum":0},"id":{"type":"string"},"items":{"type":"array","minItems":1,"maxItems":32,"items":{"type":"object","properties":{"id":{"type":"string"},"title":{"type":"string"},"requirements":{"type":"string"},"acceptance":{"type":"array","items":{"type":"string"},"minItems":1},"parentId":{"type":"string"},"dependencies":{"type":"array","items":{"type":"string"}},"priority":{"type":"integer"},"thirdLevelReason":{"type":"string"}},"required":["id","title","requirements","acceptance","parentId"],"additionalProperties":false}}},"required":["expectedRevision","id","items"],"additionalProperties":false}"""))
    val report = HostAction("report", "对授权任务的当前执行序号汇报进度和证据；不能完成验收、派发或改变身份。",
        schema("""{"type":"object","properties":{"expectedRevision":{"type":"integer","minimum":0},"progress":{"type":"integer","minimum":0,"maximum":100},"note":{"type":"string","maxLength":16000}},"required":["expectedRevision","progress","note"],"additionalProperties":false}"""))
    return HostModule("builtin.tasks", listOf(HostService("tasks", 1, listOf(read, propose, report)) { invocation, action, args ->
        withContext(dispatcher) {
            // load 幂等且串行化；恢复过程中可能已有旧快照，不能据此提前提供读写能力。
            controller.load()
            if (!controller.state.value.ready) throw HostRuntimeException("UNAVAILABLE", "任务尚未完成恢复")
            val before = controller.state.value.snapshot ?: throw HostRuntimeException("UNAVAILABLE", "任务存储不可用")
            if (controller.state.value.blocked) throw HostRuntimeException("UNAVAILABLE", "任务存储已锁定")
            val id = invocation.identity.scope["taskId"] ?: throw HostRuntimeException("SCOPE_REQUIRED", "未绑定任务")
            val task = before.tasks.firstOrNull { it.id == id } ?: throw HostRuntimeException("NOT_FOUND", "授权任务不存在")
            fun fields(vararg expected: String) { require(args.keys == expected.toSet()) { "动作参数不匹配" } }
            fun expectedRevision(): Long = (args["expectedRevision"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                ?.also { require(it == before.revision) { "先读取当前版本再决定，不能重放写入" } } ?: error("缺少版本")
            when (action) {
                "read" -> {
                    fields()
                    val selected = listOf(task) + TaskRules.descendants(id, before.tasks)
                    buildJsonObject {
                        put("revision", before.revision)
                        put("requirementsVersion", task.revisions.size)
                        put("tasks", JsonArray(selected.map { Json.encodeToJsonElement(LocalTask.serializer(), it) }))
                    }
                }
                "propose" -> {
                    fields("expectedRevision", "id", "items")
                    val revision = expectedRevision()
                    val proposalId = (args["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("方案 ID 无效")
                    val items = args["items"] as? JsonArray ?: error("拆解条目无效")
                    require(items.size in 1..32)
                    val drafts = items.map { Json.decodeFromJsonElement(TaskDraft.serializer(), it) }
                    val saved = controller.propose(TaskProposal(proposalId, id, task.revisions.size, drafts, invocation.identity.owner), revision)
                    if (!saved) throw HostRuntimeException("PROPOSAL_REJECTED", "方案未保存，请重新读取任务版本与状态")
                    buildJsonObject { put("saved", true); put("dispatched", false); put("revision", controller.state.value.snapshot?.revision) }
                }
                "report" -> {
                    fields("expectedRevision", "progress", "note"); val revision = expectedRevision()
                    require(invocation.identity.scope["attempt"] == task.attempt.toString() && task.phase == TaskPhase.RUNNING) { "执行身份或状态不匹配" }
                    val progress = (args["progress"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: error("进度无效")
                    val note = (args["note"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("证据无效")
                    val saved = controller.reportModel(id, task.attempt, revision, progress, note, invocation.identity.owner)
                    if (!saved) throw HostRuntimeException("REPORT_REJECTED", "汇报未保存，请重新读取当前领取与任务版本")
                    buildJsonObject { put("saved", true); put("revision", controller.state.value.snapshot?.revision) }
                }
                else -> throw HostRuntimeException("NOT_FOUND", "任务动作未注册")
            }
        }
    }), contributions = listOf(HostContribution("native.tasks.controller", "native.tasks.controller", payload = controller)))
}
