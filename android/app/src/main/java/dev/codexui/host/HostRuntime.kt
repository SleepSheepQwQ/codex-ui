package dev.codexui.host

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import java.util.Collections

enum class HostCaller { USER, MODEL, EXTENSION }

data class HostIdentity(val owner: String, val kind: HostCaller, val scope: Map<String, String> = emptyMap())
data class HostAction(val name: String, val description: String, val inputSchema: JsonObject, val userOnly: Boolean = false)
data class HostInvocation(val identity: HostIdentity, val service: String, val action: String)
data class HostService(
    val id: String,
    val version: Int,
    val actions: List<HostAction>,
    val invoke: suspend (HostInvocation, String, JsonObject) -> JsonElement,
)
data class HostDependency(val service: String, val version: Int)
/** payload 由平台解释：可为原生 Composable 工厂或网页组件，不强制降格成固定表单 DSL。 */
data class HostContribution(val id: String, val slot: String, val order: Int = 0, val payload: Any)
data class HostModule(
    val id: String,
    val services: List<HostService>,
    val dependencies: List<HostDependency> = emptyList(),
    val contributions: List<HostContribution> = emptyList(),
    val dispose: () -> Unit = {},
)
data class HostAudit(val sequence: Long, val owner: String, val service: String, val action: String, val outcome: String)
data class HostInventory(val revision: Long = 0, val modules: Set<String> = emptySet())

/** 不可由模型 JSON 构造的进程内能力句柄。网络适配器可把短期凭证映射到它。 */
class HostPermit internal constructor()
class HostRuntimeException(val code: String, message: String) : IllegalStateException(message)

/**
 * 与 Compose、MCP、脚本引擎和任务栏均无依赖的小内核。
 * 模块实现仅供可信代码；不把 JVM 同进程扩展冒充沙箱。非可信代码只能通过受控适配器调用。
 * 热替换/卸载在有调用时拒绝，禁止一半旧实现一半新实现；不会自动重放失败调用。
 */
class HostRuntime(private val auditLimit: Int = 512) {
    private data class Installed(val module: HostModule, var calls: Int = 0)
    private data class Provider(val module: String, val service: HostService, val actions: Map<String, HostAction>)
    private data class Grant(val identity: HostIdentity, val actions: Set<Pair<String, String>>, var active: Boolean = true)
    private val lock = Any()
    private val modules = linkedMapOf<String, Installed>()
    private val providers = linkedMapOf<String, Provider>()
    private val grants = java.util.IdentityHashMap<HostPermit, Grant>()
    private val _inventory = MutableStateFlow(HostInventory())
    val inventory = _inventory.asStateFlow()
    private val auditRing = ArrayDeque<HostAudit>()
    private val _events = MutableSharedFlow<HostAudit>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events = _events.asSharedFlow()
    fun auditSnapshot(): List<HostAudit> = synchronized(lock) { auditRing.toList() }
    private var sequence = 0L
    private var calls = 0
    init { require(auditLimit in 1..4096) }
    private fun fail(code: String, text: String): Nothing = throw HostRuntimeException(code, text)
    private fun name(value: String) {
        require(value.matches(Regex("[a-zA-Z][a-zA-Z0-9_.-]{0,127}"))) { "模块、服务和动作名无效" }
    }
    private fun changed() { _inventory.value = HostInventory(_inventory.value.revision + 1, Collections.unmodifiableSet(modules.keys.toSet())) }
    private fun revokeServices(services: Set<String>) {
        val iterator = grants.values.iterator()
        while (iterator.hasNext()) {
            val grant = iterator.next()
            if (grant.actions.any { it.first in services }) { grant.active = false; iterator.remove() }
        }
    }
    private fun freeze(value: JsonElement, depth: Int = 0): JsonElement {
        require(depth <= 24) { "服务 schema 嵌套过深" }
        return when (value) {
            is JsonObject -> JsonObject(Collections.unmodifiableMap(value.mapValues { freeze(it.value, depth + 1) }))
            is JsonArray -> JsonArray(Collections.unmodifiableList(value.map { freeze(it, depth + 1) }))
            else -> value
        }
    }

    fun install(module: HostModule, replace: Set<String> = emptySet()) = synchronized(lock) {
        name(module.id)
        if (module.id in modules) fail("MODULE_EXISTS", "模块已安装，请先在空闲时卸载")
        require(modules.size < 64 && module.services.size <= 32 && module.dependencies.size <= 64 && module.contributions.size <= 64) { "模块容量已达上限" }
        require(providers.keys.union(module.services.map { it.id }).size <= 128)
        require(modules.values.sumOf { it.module.contributions.size } + module.contributions.size <= 256)
        require(module.services.map { it.id }.distinct().size == module.services.size)
        require(module.contributions.map { it.id }.distinct().size == module.contributions.size)
        module.services.forEach { service ->
            name(service.id); require(service.version > 0 && service.actions.size in 1..128)
            require(service.actions.map { it.name }.distinct().size == service.actions.size)
            service.actions.forEach {
                name(it.name)
                require('.' !in it.name && "${service.id}.${it.name}".length <= 128) { "动作名不能含点，完整工具名不能超过 128 字符" }
                require(it.description.length <= 2048 && freeze(it.inputSchema).toString().toByteArray(Charsets.UTF_8).size <= 8192) { "动作描述或 schema 过大" }
            }
            providers[service.id]?.let { existing ->
                if (service.id !in replace) fail("EXPLICIT_REPLACEMENT_REQUIRED", "替换内置服务必须明确指定")
                if (modules.getValue(existing.module).calls != 0) fail("BUSY", "旧模块仍有在途调用，不能热替换")
                if (service.version != existing.service.version) fail("INCOMPATIBLE_API", "替换必须维持服务契约版本")
            }
        }
        require(replace.all { id -> providers.containsKey(id) && module.services.any { it.id == id } }) { "替换目标必须存在并在本模块提供" }
        module.dependencies.forEach { dependency ->
            if (providers[dependency.service]?.service?.version != dependency.version) fail("MISSING_DEPENDENCY", "缺少兼容服务 ${dependency.service}")
            require(module.services.none { it.id == dependency.service }) { "模块不能依赖其替换目标，避免递归自调用" }
        }
        module.contributions.forEach { name(it.id); name(it.slot) }
        // 替换会改变已有模块的依赖目标；不仅检查新模块自身，检查替换后的完整图。
        val owners = providers.mapValues { it.value.module }.toMutableMap()
        module.services.forEach { owners[it.id] = module.id }
        val definitions = modules.mapValues { it.value.module }.toMutableMap().apply { put(module.id, module) }
        val visiting = mutableSetOf<String>(); val visited = mutableSetOf<String>()
        fun visit(id: String) {
            if (id in visited) return
            if (!visiting.add(id)) fail("DEPENDENCY_CYCLE", "替换后的模块依赖形成循环")
            definitions.getValue(id).dependencies.forEach { owners[it.service]?.let(::visit) }
            visiting.remove(id); visited.add(id)
        }
        definitions.keys.forEach(::visit)
        // 复制容器，安装者后续修改列表不能改变内核的契约和依赖图。
        val detached = module.copy(services = module.services.map { service -> service.copy(actions = service.actions.map { it.copy(inputSchema = freeze(it.inputSchema) as JsonObject) }) },
            dependencies = module.dependencies.toList(), contributions = module.contributions.toList())
        revokeServices(replace)
        modules[module.id] = Installed(detached)
        detached.services.forEach { providers[it.id] = Provider(module.id, it, it.actions.associateBy(HostAction::name)) }
        changed()
    }

    fun uninstall(id: String) {
        val dispose = synchronized(lock) {
            val installed = modules[id] ?: fail("NOT_FOUND", "模块未安装")
            if (installed.calls != 0) fail("BUSY", "模块有在途调用，不能卸载")
            val removing = providers.filterValues { it.module == id }.keys
            if (modules.values.any { it.module.id != id && it.module.dependencies.any { dependency -> dependency.service in removing } }) {
                fail("DEPENDENTS_ACTIVE", "仍有模块依赖这些服务，请先卸载调用方或明确替换服务")
            }
            removing.forEach(providers::remove)
            modules.remove(id)
            // 不复活被覆盖的旧提供者；恢复必须显式安装并重新授权。
            revokeServices(removing)
            changed()
            installed.module.dispose
        }
        // 清理异常不能让已卸载模块重新出现，也不阻止其他模块工作。
        runCatching(dispose)
    }

    fun grant(identity: HostIdentity, actions: Set<Pair<String, String>>): HostPermit = synchronized(lock) {
        require(grants.size < 256) { "能力句柄已达上限，请先撤销旧句柄" }
        require(identity.owner.isNotBlank() && identity.owner.length <= 256 && actions.isNotEmpty() && actions.size <= 128)
        require(identity.scope.size <= 16 && identity.scope.all { it.key.length <= 128 && it.value.length <= 2048 })
        actions.forEach { (service, action) ->
            val target = providers[service]?.actions?.get(action) ?: fail("NOT_FOUND", "未注册的能力")
            if (target.userOnly && identity.kind != HostCaller.USER) fail("USER_ONLY", "此能力只能由用户操作")
        }
        HostPermit().also { grants[it] = Grant(identity.copy(scope = Collections.unmodifiableMap(identity.scope.toMap())), actions.toSet()) }
    }
    fun revoke(permit: HostPermit) = synchronized(lock) { grants.remove(permit)?.active = false }
    fun isActive(permit: HostPermit): Boolean = synchronized(lock) { grants[permit]?.active == true }

    fun describe(permit: HostPermit): List<Pair<String, HostAction>> = synchronized(lock) {
        val grant = grants[permit]?.takeIf { it.active } ?: fail("REVOKED", "能力授权已撤销")
        grant.actions.mapNotNull { (service, action) -> providers[service]?.actions?.get(action)?.let { service to it } }
    }
    fun contributions(slot: String): List<HostContribution> = synchronized(lock) {
        modules.values.flatMap { it.module.contributions }.filter { it.slot == slot }.sortedWith(compareBy({ it.order }, { it.id }))
    }

    suspend fun call(permit: HostPermit, service: String, action: String, arguments: JsonObject): JsonElement {
        currentCoroutineContext().ensureActive()
        val captured = synchronized(lock) {
            val grant = grants[permit]?.takeIf { it.active } ?: fail("REVOKED", "能力授权已撤销")
            if ((service to action) !in grant.actions) fail("DENIED", "没有此动作的授权")
            val target = providers[service] ?: fail("NOT_FOUND", "服务已卸载")
            val descriptor = target.actions[action] ?: fail("NOT_FOUND", "动作不存在")
            if (descriptor.userOnly && grant.identity.kind != HostCaller.USER) fail("USER_ONLY", "必须由用户操作")
            if (calls >= 256) fail("BUSY", "宿主在途调用已达上限")
            calls++
            modules.getValue(target.module).calls++
            Triple(grant, target, HostInvocation(grant.identity, service, action))
        }
        val (grant, target, invocation) = captured
        var outcome = "failed"
        try {
            // 服务实现负责动作输入 schema 与领域校验；scope 由授权者绑定，不接受模型自报身份。
            val result = target.service.invoke(invocation, action, arguments)
            currentCoroutineContext().ensureActive()
            synchronized(lock) { if (!grant.active) fail("REVOKED", "调用期间授权已撤销；操作可能已提交，不可自动重放") }
            outcome = "completed"
            return result
        } catch (cancelled: CancellationException) { outcome = "cancelled"; throw cancelled }
        finally {
            synchronized(lock) {
                modules.getValue(target.module).calls--
                calls--
                val event = HostAudit(++sequence, grant.identity.owner, service, action, outcome)
                if (auditRing.size == auditLimit) auditRing.removeFirst()
                auditRing.addLast(event)
                _events.tryEmit(event) // 慢观察者不阻塞调用；精确记录按需读取有界环，不逐次复制整个列表。
            }
        }
    }
}
