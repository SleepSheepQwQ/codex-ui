package dev.codexui.tasks

import dev.codexui.plugin.PluginDataException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class TaskReply(val status: String, val text: String?)
data class TaskInspection(val stopped: Boolean, val status: String?, val text: String?)

/** 只适配已经存在的会话协议；没有任务 HTTP、隐藏请求、自动审批或备用供应商。 */
interface TaskBackend {
    fun dispatchProblem(endpoint: String): String?
    suspend fun create(task: LocalTask): String
    suspend fun send(task: LocalTask, prompt: String): String
    suspend fun await(task: LocalTask): TaskReply
    suspend fun interrupt(task: LocalTask)
    suspend fun inspect(task: LocalTask): TaskInspection
    /** 只释放本地事件游标等资源，不代表停止后端执行者。 */
    fun release(taskId: String) {}
}

data class TaskBoardState(
    val snapshot: LocalTaskSnapshot? = null,
    /** 读取、迁移到 CHECK 以及启用持久化屏障均已完成；仅有快照不等于可写。 */
    val ready: Boolean = false,
    val message: String = "尚未读取本地任务",
    val blocked: Boolean = false,
    val queued: Set<String> = emptySet(),
    val requestLimit: Int = 0,
    val reserved: Int = 0,
)

/**
 * 前端调度器：同一时间最多一个执行者，避免声称提示词能提供文件隔离。
 * 每次执行先持久化意图/序号，再创建会话，再持久化会话，再发送。
 * 任一步结果未知均停止，不重发；进程恢复只读取并标待核对，不恢复授权。
 * 所有公开入口（包括 revoke）及 scope 必须在同一宿主调度线程使用，Android 使用 Main。
 * 持久化单独切 IO；网络等待不持有 lock，revoke 可即时阻止后续派发。
 */
class TaskBoardController(
    private val store: LocalTaskStore,
    private val backend: TaskBackend,
    private val scope: CoroutineScope,
    private val stamp: () -> String = { java.time.Instant.now().toString() },
    /** 宿主在此持久化“曾启用任务”标记；成功之前不得读取任务或执行任何动作。 */
    private val beforeLoad: suspend () -> Unit = {},
) {
    private val _state = MutableStateFlow(TaskBoardState())
    val state = _state.asStateFlow()
    private val lock = Mutex()
    private val authorized = mutableSetOf<String>()
    private var execution: Job? = null
    private var generation = 0L
    private var loaded = false
    private var halted = false

    private val snapshot get() = checkNotNull(_state.value.snapshot) { "请先读取本地任务" }
    private fun audit(task: LocalTask, note: String) = task.copy(audit = task.audit + "${stamp()} $note")
    private fun message(text: String) { _state.value = _state.value.copy(message = text, queued = authorized.toSet()) }
    private fun usable() {
        check(!_state.value.blocked) { "存储状态不明，请先重新读取核对" }
        check(_state.value.ready) { "任务尚未完成读取与恢复，暂不可操作" }
    }
    private suspend fun save(document: LocalTaskDocument) {
        // 输入不合法没有提交风险，不能让模型用一个越界进度把整个任务板锁死。
        TaskRules.validate(document)
        try {
            val next = withContext(Dispatchers.IO) { store.write(snapshot.revision, document) }
            _state.value = _state.value.copy(snapshot = next)
        } catch (error: Exception) {
            if (error is PluginDataException && error.code == "CAPACITY_EXCEEDED") throw error
            authorized.clear(); generation++; halted = true
            _state.value = _state.value.copy(blocked = true, ready = false, queued = emptySet(),
                message = "保存失败，已禁止继续派发；旧执行者可能仍在运行。请重新读取核对。")
            throw error
        }
    }
    private suspend fun change(id: String, update: (LocalTask) -> LocalTask) {
        check(snapshot.tasks.any { it.id == id }) { "任务不存在" }
        save(snapshot.document.copy(tasks = snapshot.tasks.map { if (it.id == id) update(it) else it }))
    }
    /** 记录已满时至少提交 CHECK 状态，不裁剪既有记录或遗留无法核对的 STARTING。 */
    private suspend fun markUnknown(ids: Set<String>, note: String): Boolean {
        val before = snapshot.document
        try {
            save(before.copy(tasks = before.tasks.map { if (it.id in ids) audit(it.copy(phase = TaskPhase.CHECK), note) else it }))
            return true
        } catch (error: Exception) {
            if (error is CancellationException || _state.value.blocked) throw error
            // CHECK 比活动状态名称短；去掉本次新增审计后不会增加已提交文档容量。
            save(before.copy(tasks = before.tasks.map { if (it.id in ids) it.copy(phase = TaskPhase.CHECK) else it }))
            return false
        }
    }
    private suspend fun action(work: suspend () -> Unit): Boolean {
        return try { lock.withLock { usable(); work() }; pump(); true }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { if (!_state.value.blocked) message(error.message ?: "任务操作失败"); false }
    }

    suspend fun load() {
        lock.withLock {
            if (loaded && _state.value.ready && !_state.value.blocked) return
            _state.value = _state.value.copy(ready = false)
            try {
                check(execution?.isActive != true) { "请等待在途执行停止后再读取" }
                beforeLoad()
                val read = withContext(Dispatchers.IO) { store.read() }
                _state.value = _state.value.copy(snapshot = read, blocked = false)
                // 崩溃或取消可能发生在任何提交点；不根据旧状态推断执行者已经停止。
                val recovered = read.tasks.filter { it.phase in TaskRules.active }.map { it.id }.toSet()
                val recorded = recovered.isEmpty() || markUnknown(recovered, "恢复：执行结果未知，未重发")
                authorized.clear(); halted = false; loaded = true
                _state.value = _state.value.copy(ready = true)
                message(if (recorded) "本地任务已读取；没有恢复旧授权或自动执行" else "本地任务已读取并标待核对；记录容量不足，未追加恢复审计。原记录未裁剪，没有恢复授权")
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                _state.value = _state.value.copy(blocked = true, ready = false, message = "读取失败：${error.message}。原数据未清空。")
            }
        }
    }

    suspend fun publish(task: LocalTask) = action {
        require(snapshot.tasks.none { it.id == task.id }) { "任务 ID 已使用" }
        require(task.phase == TaskPhase.READY && task.attempt == 0 && task.audit.isEmpty() &&
            task.evidence.isEmpty() && task.revisions.isEmpty() && task.threadId == null && task.turnId == null) { "新任务不能携带执行记录" }
        task.parentId?.let { parentId ->
            val parent = snapshot.tasks.first { it.id == parentId }
            require((TaskRules.ancestors(parent, snapshot.tasks) + parent).all { it.phase == TaskPhase.READY }) { "只能在尚待执行的任务下拆解" }
        }
        save(snapshot.document.copy(tasks = snapshot.tasks + audit(task, "用户发布；尚未授权执行")))
        message("任务已发布，未请求模型")
    }

    suspend fun propose(proposal: TaskProposal, expectedRevision: Long) = action {
        require(snapshot.revision == expectedRevision) { "任务版本已变化，请先读取" }
        require(proposal.decision == "pending" && snapshot.document.proposals.none { it.id == proposal.id }) { "方案重复或决策无效" }
        val root = snapshot.tasks.first { it.id == proposal.taskId }
        require(root.phase == TaskPhase.READY && root.revisions.size == proposal.requirementsVersion) { "原要求或任务状态已变化" }
        val candidates = proposalTasks(proposal, root)
        TaskRules.validate(snapshot.document.copy(tasks = snapshot.tasks + candidates))
        val allowed = setOf(root.id) + candidates.map { it.id }
        require(candidates.all { it.parentId in allowed }) { "方案不能修改任务树之外的父任务" }
        save(snapshot.document.copy(proposals = snapshot.document.proposals + proposal))
        message("模型拆解方案已保存，等待用户检查；没有创建工人或派发任务")
    }

    private fun proposalTasks(proposal: TaskProposal, root: LocalTask): List<LocalTask> = proposal.items.map { item ->
        LocalTask(item.id, item.title, item.requirements, item.acceptance, root.endpoint,
            parentId = item.parentId, dependencies = item.dependencies, priority = item.priority,
            thirdLevelReason = item.thirdLevelReason, cwd = root.cwd, model = root.model, effort = root.effort)
    }

    suspend fun decideProposal(id: String, accepted: Boolean) = action {
        val proposal = snapshot.document.proposals.first { it.id == id }
        require(proposal.decision == "pending") { "方案已经处理" }
        val root = snapshot.tasks.first { it.id == proposal.taskId }
        require(!accepted || root.phase == TaskPhase.READY && root.revisions.size == proposal.requirementsVersion) { "原要求或任务状态已变化，请重新提交方案" }
        val candidates = if (accepted) proposalTasks(proposal, root).map { audit(it, "用户接纳拆解方案 $id；未授权执行") } else emptyList()
        save(snapshot.document.copy(tasks = snapshot.tasks + candidates, proposals = snapshot.document.proposals.map {
            if (it.id == id) it.copy(decision = if (accepted) "accepted" else "rejected") else it
        }))
        message(if (accepted) "方案已接纳，可逐项点击派发；尚未授权执行" else "方案已拒绝，未派发")
    }

    suspend fun revise(id: String, requirements: String, acceptance: List<String>, reason: String) = action {
        require(reason.isNotBlank()) { "修改原要求必须说明原因" }
        val task = snapshot.tasks.first { it.id == id }
        require(task.phase in setOf(TaskPhase.READY, TaskPhase.PAUSED) && TaskRules.descendants(id, snapshot.tasks).none {
            it.phase in TaskRules.active || it.phase == TaskPhase.CHECK
        }) { "执行中或未核对任务不能重规划" }
        authorized.clear()
        change(id) { audit(it.copy(requirements = requirements, acceptance = acceptance,
            checks = acceptance.map { false }, progress = 0,
            revisions = it.revisions + TaskRevision(it.requirements, it.acceptance, reason)), "用户重规划：$reason") }
        message("新要求已版本化保存；原要求仍可查看，需重新授权")
    }

    private fun dispatchTarget(id: String, expectedRevision: Long): LocalTask {
        require(snapshot.revision == expectedRevision) { "任务已变化，请重新查看授权范围" }
        require(execution?.isActive != true && authorized.isEmpty()) { "请先停止上一批调度" }
        val task = snapshot.tasks.firstOrNull { it.id == id } ?: error("任务不存在")
        backend.dispatchProblem(task.endpoint)?.let { error(it) }
        require(snapshot.tasks.none { it.phase in TaskRules.active || it.phase == TaskPhase.CHECK }) { "先核对旧执行者，不能绕过未知任务启动新工人" }
        return task
    }

    /** 用户逐项派发：只接受刚刚核对过的这一项，不授权其子树，也不排队等待条件变更。 */
    suspend fun dispatchOne(id: String, expectedRevision: Long) = action {
        val task = dispatchTarget(id, expectedRevision)
        require(TaskRules.ready(task, snapshot.tasks)) { "所选任务暂不可执行，请核对子任务、依赖、暂停状态及执行次数" }
        require(hasRecordCapacity(task)) { "任务记录容量不足以保留执行与验收证据" }
        generation++; halted = false
        _state.value = _state.value.copy(requestLimit = 1, reserved = 0)
        message("仅派发所选任务 ${task.id} 一回合，不自动推进其他任务")
        reserveAndStart(task, expectedRevision)
    }

    /** 用户明确授权自动推进整个子树。上限为 1 仍按优先级选取，不能代替 dispatchOne。 */
    suspend fun authorize(id: String, requestLimit: Int, expectedRevision: Long = snapshot.revision) = action {
        require(requestLimit in 1..48) { "本批派发回合上限必须为 1–48" }
        val task = dispatchTarget(id, expectedRevision)
        val group = listOf(task) + TaskRules.descendants(id, snapshot.tasks)
        authorized += group.filter { it.phase == TaskPhase.READY }.map { it.id }
        require(authorized.isNotEmpty()) { "没有待执行任务" }
        generation++; halted = false
        _state.value = _state.value.copy(requestLimit = requestLimit, reserved = 0)
        message("已授权 ${authorized.size} 项；最多 $requestLimit 次派发回合（不是内部模型请求数），串行执行；验收不会自动通过")
    }

    /** 前后台切换、断线或用户停止立即撤销后续派发，不因回前台/重连自动恢复。 */
    fun revoke(reason: String) {
        authorized.clear(); generation++
        message(reason)
    }

    private suspend fun pump() {
        lock.withLock {
            if (halted || !_state.value.ready || _state.value.blocked || authorized.isEmpty() || execution?.isActive == true) return
            if (snapshot.tasks.any { it.phase in TaskRules.active || it.phase == TaskPhase.CHECK }) {
                message("存在活动或待核对执行者，未继续派发"); return
            }
            if (_state.value.reserved >= _state.value.requestLimit) {
                revoke("本批派发回合预算已达上限；未派发的任务保留，需重新明确授权"); return
            }
            val task = snapshot.tasks.filter { it.id in authorized && TaskRules.ready(it, snapshot.tasks) }
                .sortedWith(compareByDescending<LocalTask> { it.priority }.thenBy { it.id }).firstOrNull()
                ?: run { message("等待依赖或子任务独立验收；无可执行项"); return }
            if (!hasRecordCapacity(task)) {
                revoke("任务记录容量不足以保留执行与验收证据；请先导出处理，不会派发或静默裁剪"); return
            }
            backend.dispatchProblem(task.endpoint)?.let { revoke("已停止后续派发：$it"); return }
            reserveAndStart(task)
        }
    }

    private fun hasRecordCapacity(task: LocalTask) = task.audit.size <= 120 && task.evidence.size <= 14

    /** 两种派发共用同一执行槽与预算。必须持有 lock；失败不退还、不自动重试。 */
    private fun reserveAndStart(task: LocalTask, selectedRevision: Long? = null) {
        val runGeneration = generation
        authorized -= task.id
        _state.value = _state.value.copy(reserved = _state.value.reserved + 1, queued = authorized.toSet())
        val job = scope.launch(start = CoroutineStart.LAZY) { execute(task.id, runGeneration, selectedRevision) }
        execution = job
        job.start()
    }

    private suspend fun execute(id: String, runGeneration: Long, selectedRevision: Long?) {
        var lease = -1
        try {
            var task = lock.withLock {
                usable()
                check(generation == runGeneration && !halted) { "授权已撤回，未创建执行意图" }
                check(selectedRevision == null || snapshot.revision == selectedRevision) { "所选任务版本已变化，未派发" }
                val old = snapshot.tasks.first { it.id == id }
                check(TaskRules.ready(old, snapshot.tasks) && hasRecordCapacity(old)) { "所选任务已不可执行，未派发" }
                val next = old.copy(phase = TaskPhase.STARTING, attempt = old.attempt + 1,
                    progress = 0, checks = old.acceptance.map { false }, threadId = null, turnId = null)
                lease = next.attempt
                // 构造完整交接上下文也必须在外部动作之前失败。
                TaskRules.prompt(next, snapshot.tasks)
                val mode = if (selectedRevision == null) "子树授权" else "单项派发（版本 $selectedRevision）"
                change(id) { audit(next, "$mode：已持久化发送意图；领取序号 $lease") }
                next
            }
            fun checkDispatch() {
                check(generation == runGeneration && !halted && !_state.value.blocked) { "授权已撤回，未继续发送" }
                backend.dispatchProblem(task.endpoint)?.let { error(it) }
            }
            checkDispatch()
            val threadId = backend.create(task)
            lock.withLock {
                change(id) { audit(it.copy(threadId = threadId), "已绑定独立会话 $threadId") }
                task = snapshot.tasks.first { it.id == id }
            }
            checkDispatch()
            val turnId = backend.send(task, TaskRules.prompt(task, snapshot.tasks))
            lock.withLock {
                change(id) { audit(it.copy(turnId = turnId,
                    phase = if (it.phase == TaskPhase.STOPPING) TaskPhase.STOPPING else TaskPhase.RUNNING), "已确认回合 $turnId") }
                task = snapshot.tasks.first { it.id == id }
            }
            // 撤授权不伪造中断；若用户在 send 在途时暂停，拿到回合后补发一次真实 interrupt。
            if (task.phase == TaskPhase.STOPPING) backend.interrupt(task)
            val reply = backend.await(task)
            lock.withLock {
                val current = snapshot.tasks.first { it.id == id }
                if (current.attempt != lease) return@withLock
                when {
                    reply.status == "completed" && !reply.text.isNullOrBlank() -> change(id) {
                        audit(it.copy(phase = TaskPhase.REVIEW, progress = 100,
                            evidence = it.evidence + reply.text), "执行结束，仅提交待验收；并未通过验收")
                    }
                    reply.status == "interrupted" -> change(id) { audit(it.copy(phase = TaskPhase.PAUSED), "后端已确认回合中断") }
                    else -> {
                        authorized.clear()
                        change(id) { audit(it.copy(phase = TaskPhase.CHECK), "回合状态 ${reply.status} 或缺少交付文本，需人工核对") }
                    }
                }
                message("${current.title}：${snapshot.tasks.first { it.id == id }.phase.label}")
            }
        } catch (error: Exception) {
            withContext(NonCancellable) {
                lock.withLock {
                    authorized.clear()
                    if (!_state.value.blocked && _state.value.snapshot != null) {
                        try {
                            val task = snapshot.tasks.first { it.id == id }
                            val recorded = task.attempt != lease || task.phase !in TaskRules.active ||
                                markUnknown(setOf(id), "执行未确认，禁止重发；请核对会话与工作区")
                            message("执行未确认：${error.message ?: "连接或操作已取消"}；未自动重试" + if (recorded) "" else "；记录容量不足，未追加本次审计，既有记录未裁剪")
                        } catch (_: Exception) {
                            authorized.clear(); halted = true
                            _state.value = _state.value.copy(blocked = true, ready = false, queued = emptySet(), message = "无法保存执行核对状态，已锁定派发；旧执行者可能仍在运行，请重新读取核对")
                        }
                    }
                }
            }
            if (error is CancellationException) throw error
        } finally {
            runCatching { backend.release(id) }
            execution = null
            // 只有仍明确授权的同批任务可以接续；失败路径已清空 authorized。
            if (runGeneration == generation) scope.launch { pump() }
        }
    }

    suspend fun pause(id: String) {
        var target: LocalTask? = null
        action {
            revoke("已撤销本批后续派发；正在处理暂停")
            val group = setOf(id) + TaskRules.descendants(id, snapshot.tasks).map { it.id }
            save(snapshot.document.copy(tasks = snapshot.tasks.map { task ->
                when {
                    task.id !in group -> task
                    task.phase == TaskPhase.STOPPING -> task.also { target = it }
                    task.phase in TaskRules.active -> audit(task.copy(phase = TaskPhase.STOPPING), "用户请求真实中断；尚未确认停止").also { target = it }
                    task.phase == TaskPhase.READY -> audit(task.copy(phase = TaskPhase.PAUSED), "用户暂停待办")
                    else -> task
                }
            }))
        }
        target?.let { task ->
            if (task.turnId == null) { message("暂停请求已记录，等待在途创建/发送结束后核对；尚未证明工人已停止"); return }
            try {
                backend.interrupt(task)
                message("已请求中断，等待后端回合结束确认；没有宣称已经停止")
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                action { change(task.id) { audit(it.copy(phase = TaskPhase.CHECK), "中断未确认；不自动重试") } }
            }
        }
    }

    suspend fun stopAll() {
        revoke("紧急停止：已撤销全部后续派发")
        val tasks = _state.value.snapshot?.tasks.orEmpty()
        tasks.filter { it.parentId == null && (it.phase in TaskRules.active || TaskRules.descendants(it.id, tasks).any { row -> row.phase in TaskRules.active }) }
            .forEach { pause(it.id) }
    }

    suspend fun resume(id: String) = action {
        val group = setOf(id) + TaskRules.descendants(id, snapshot.tasks).map { it.id }
        require(snapshot.tasks.filter { it.id in group }.none { it.phase in TaskRules.active || it.phase == TaskPhase.CHECK }) { "旧执行者尚未核对" }
        save(snapshot.document.copy(tasks = snapshot.tasks.map {
            if (it.id in group && it.phase == TaskPhase.PAUSED) audit(it.copy(phase = TaskPhase.READY), "用户恢复待办；未授权发送") else it
        }))
        message("已恢复待办；需重新明确授权执行")
    }

    suspend fun inspect(id: String) {
        val task = _state.value.snapshot?.tasks?.firstOrNull { it.id == id } ?: return
        try {
            usable()
            require(execution?.isActive != true) { "本地执行器仍在等待，不得提前释放；请等待回合结束或执行器退出" }
            require(task.phase == TaskPhase.CHECK || task.phase == TaskPhase.STOPPING) { "当前状态无需核对" }
            require(task.threadId != null) { "创建结果未带回会话 ID，无法自动核对；请手动检查后端会话和工作区" }
            val result = backend.inspect(task)
            action {
                require(execution?.isActive != true) { "本地执行器仍在等待，不得提前释放" }
                check(snapshot.tasks.first { it.id == id } == task) { "任务已变化，请重新核对" }
                require(task.phase == TaskPhase.CHECK || task.phase == TaskPhase.STOPPING) { "当前状态无需核对" }
                require(result.stopped) { "后端仍在执行或状态未知；不释放执行权" }
                if (result.status == "completed" && !result.text.isNullOrBlank()) change(id) {
                    audit(it.copy(phase = TaskPhase.REVIEW, progress = 100, evidence = it.evidence + result.text), "只读核对：已恢复交付，仍待用户验收")
                } else change(id) { audit(it.copy(phase = TaskPhase.PAUSED), "只读核对：后端无在途回合，仍需用户检查工作区后恢复") }
                message("核对完成；没有重发任务")
            }
        } catch (error: Exception) { if (error is CancellationException) throw error; message("核对失败：${error.message}；保持原状态") }
    }

    suspend fun reconcile(id: String, note: String, stoppedConfirmed: Boolean) = action {
        require(stoppedConfirmed && note.isNotBlank()) { "必须明确核对旧执行者已停止、工作区与未确认写入，并留下证据" }
        require(execution?.isActive != true) { "本地执行器仍在等待，不能提前释放" }
        change(id) {
            require(it.phase in setOf(TaskPhase.CHECK, TaskPhase.STOPPING)) { "任务不在待核对状态" }
            audit(it.copy(phase = TaskPhase.PAUSED, evidence = it.evidence + "用户人工核对：$note"), "用户确认旧执行者已停止、工作区已核验；未自动重发")
        }
        message("已记录人工核对，任务保持暂停；恢复和执行都需明确操作")
    }

    suspend fun report(id: String, progress: Int, note: String) = action {
        change(id) {
            require(it.phase != TaskPhase.ARCHIVED && note.isNotBlank()) { "归档不能修改，备注不能为空" }
            require(it.phase !in TaskRules.active || it.audit.size < 124 && it.evidence.size < 14) { "需为执行终态与独立验收预留记录容量" }
            audit(it.copy(progress = progress, evidence = it.evidence + "用户标注：$note"), "用户更新进度与证据")
        }
        message("标注已保存，未触发模型")
    }

    /** 模型只汇报绑定的当前领取；在同一临界区核对 revision/attempt，不能借用户入口绕过。 */
    suspend fun reportModel(id: String, attempt: Int, expectedRevision: Long, progress: Int, note: String, source: String) = action {
        require(snapshot.revision == expectedRevision) { "任务版本已变化，请先读取" }
        require(source.isNotBlank() && source.length <= 256 && note.isNotBlank() && note.length <= 16_000) { "模型来源或证据无效" }
        change(id) {
            require(it.phase == TaskPhase.RUNNING && it.attempt == attempt) { "执行身份或状态不匹配" }
            require(it.audit.size < 124 && it.evidence.size < 14) { "需为执行终态与独立验收预留记录容量" }
            audit(it.copy(progress = progress, evidence = it.evidence + "模型 $source：$note"), "模型 $source 汇报进度与证据；未通过验收")
        }
        message("模型汇报已保存，仍需独立验收")
    }

    suspend fun review(id: String, checks: List<Boolean>, accepted: Boolean, note: String) = action {
        require(note.isNotBlank()) { "请填写验收证据或驳回原因" }
        change(id) {
            require(it.phase == TaskPhase.REVIEW && checks.size == it.acceptance.size) { "任务不在待验收状态或检查项不匹配" }
            if (accepted) {
                require(checks.all { checked -> checked } && it.evidence.isNotEmpty()) { "必须逐项勾选并保留证据" }
                require(TaskRules.descendants(id, snapshot.tasks).all { row -> row.phase == TaskPhase.ARCHIVED } &&
                    it.dependencies.all { dep -> snapshot.tasks.any { row -> row.id == dep && row.phase == TaskPhase.ARCHIVED } }) { "子树和依赖未全部验收，不能归档当前任务" }
                audit(it.copy(phase = TaskPhase.ARCHIVED, checks = checks, evidence = it.evidence + "用户独立验收：$note"), "用户独立验收通过并归档；未归档后端会话")
            } else {
                authorized.clear()
                audit(it.copy(phase = if (it.rejections + 1 >= 3 || it.attempt >= 3) TaskPhase.EXHAUSTED else TaskPhase.READY,
                    rejections = it.rejections + 1, checks = checks, evidence = it.evidence + "用户驳回：$note"), "用户驳回；有限返工且需重新授权")
            }
        }
        message(if (accepted) "已独立验收并归档；父任务仍须单独集成验证" else "已驳回，未自动返工")
    }
}
