package dev.codexui.tasks

import dev.codexui.plugin.PluginDataLimits
import dev.codexui.plugin.PluginDataPersistence
import dev.codexui.plugin.PluginDataStore
import java.io.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal class TaskMemoryPersistence : PluginDataPersistence {
    private var document: String? = null
    var failWrites = false
    var beforeWrite: (() -> Unit)? = null
    @Synchronized override fun read(): String? = document
    @Synchronized override fun writeAtomic(document: String) {
        if (failWrites) throw IOException("模拟磁盘写入失败")
        beforeWrite?.invoke()
        this.document = document
    }
}

internal class FakeTaskBackend : TaskBackend {
    val calls = mutableListOf<String>()
    val awaiting = Channel<LocalTask>(48)
    val replies = Channel<TaskReply>(48)
    val released = Channel<String>(48)
    var problem: String? = null
    var onCreate: suspend (LocalTask) -> String = { "thread-${it.id}-${it.attempt}" }
    var onSend: suspend (LocalTask) -> String = { "turn-${it.id}-${it.attempt}" }
    var inspection = TaskInspection(true, "interrupted", null)
    override fun dispatchProblem(endpoint: String): String? = problem
    override suspend fun create(task: LocalTask): String {
        calls += "create:${task.id}"
        return onCreate(task)
    }
    override suspend fun send(task: LocalTask, prompt: String): String {
        calls += "send:${task.id}"
        check(prompt.contains(task.requirements))
        return onSend(task)
    }
    override suspend fun await(task: LocalTask): TaskReply {
        calls += "await:${task.id}"
        awaiting.send(task)
        return replies.receive()
    }
    override suspend fun interrupt(task: LocalTask) { calls += "interrupt:${task.id}" }
    override suspend fun inspect(task: LocalTask): TaskInspection {
        calls += "inspect:${task.id}"
        return inspection
    }
    override fun release(taskId: String) {
        calls += "release:$taskId"
        released.trySend(taskId)
    }
}

internal class TaskHarness(context: CoroutineContext, initial: LocalTaskDocument, limits: PluginDataLimits, beforeLoad: suspend () -> Unit = {}) {
    val dispatcher = context[ContinuationInterceptor] as CoroutineDispatcher
    val persistence = TaskMemoryPersistence()
    val store = LocalTaskStore(PluginDataStore(persistence, limits))
    val backend = FakeTaskBackend()
    val job = SupervisorJob(context[Job])
    val scope = CoroutineScope(context + job)
    val controller = TaskBoardController(store, backend, scope, stamp = { "2027-01-02T00:00:00Z" }, beforeLoad = beforeLoad)
    init { if (initial.tasks.isNotEmpty() || initial.proposals.isNotEmpty()) store.write(0, initial) }
    val snapshot get() = checkNotNull(controller.state.value.snapshot)
    fun task(id: String = "root") = snapshot.tasks.first { it.id == id }
    suspend fun awaiting() = withTimeout(5_000) { backend.awaiting.receive() }
    suspend fun released() = withTimeout(5_000) { backend.released.receive() }
    suspend fun phase(id: String, phase: TaskPhase) = withTimeout(5_000) {
        controller.state.first { state -> state.snapshot?.tasks?.any { it.id == id && it.phase == phase } == true }
    }
    suspend fun close() { job.cancelAndJoin() }
}

internal fun taskScenario(
    initial: LocalTaskDocument = LocalTaskDocument(),
    limits: PluginDataLimits = PluginDataLimits(),
    block: suspend CoroutineScope.(TaskHarness) -> Unit,
) = runBlocking {
    val harness = TaskHarness(coroutineContext, initial, limits)
    try {
        harness.controller.load()
        withTimeout(10_000) { block(harness) }
    } finally { harness.close() }
}
