package dev.codexui.tasks

import dev.codexui.host.HostCaller
import dev.codexui.host.HostIdentity
import dev.codexui.host.HostPermit
import dev.codexui.host.HostRuntime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class TaskHostModuleTest {
    private val empty = buildJsonObject {}
    private fun host(harness: TaskHarness) = HostRuntime().also { it.install(taskHostModule(harness.controller, harness.dispatcher)) }
    private fun permit(host: HostRuntime, taskId: String = "root", attempt: Int = 0): HostPermit = host.grant(
        HostIdentity("worker", HostCaller.MODEL, mapOf("taskId" to taskId, "attempt" to attempt.toString())),
        setOf("tasks" to "read", "tasks" to "propose", "tasks" to "report"),
    )
    private fun report(revision: Long, progress: Int = 50, note: String = "已验证的模型证据") = buildJsonObject {
        put("expectedRevision", revision); put("progress", progress); put("note", note)
    }

    @Test fun discoveryExposesOnlyThreeNonDispatchActionsAndReadIsSubtreeScoped() = taskScenario(LocalTaskDocument(tasks = listOf(
        localTask(), localTask("child", "root"), localTask("other"),
    ))) {
        val host = host(it)
        val capability = permit(host)
        assertEquals(setOf("read", "propose", "report"), host.describe(capability).map { entry -> entry.second.name }.toSet())
        val read = host.call(capability, "tasks", "read", empty).jsonObject
        assertEquals(JsonPrimitive(it.snapshot.revision), read["revision"])
        val rows = read["tasks"] as JsonArray
        assertEquals(listOf(JsonPrimitive("root"), JsonPrimitive("child")), rows.map { row -> row.jsonObject["id"] })
        assertTrue(it.backend.calls.isEmpty())
    }

    @Test fun modelProposalSavesOnlyPendingDraftUntilSeparateUserAcceptance() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        val host = host(it)
        val capability = permit(host)
        val args = Json.parseToJsonElement("""{"expectedRevision":${it.snapshot.revision},"id":"plan","items":[{"id":"child","title":"子任务","requirements":"保留需求","acceptance":["实际验证"],"parentId":"root"}]}""") as JsonObject
        val result = host.call(capability, "tasks", "propose", args).jsonObject
        assertEquals(JsonPrimitive(true), result["saved"])
        assertEquals(JsonPrimitive(false), result["dispatched"])
        assertEquals(1, it.snapshot.tasks.size)
        assertEquals("pending", it.snapshot.document.proposals.single().decision)
        assertEquals("worker", it.snapshot.document.proposals.single().source)
        assertTrue(it.backend.calls.isEmpty())
    }

    @Test fun staleUnknownAndCallerSuppliedScopeArgumentsCannotMutateTheBoard() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        val host = host(it)
        val capability = permit(host)
        val revision = it.snapshot.revision
        assertTrue(runCatching {
            host.call(capability, "tasks", "read", buildJsonObject { put("taskId", "other") })
        }.isFailure)
        assertTrue(runCatching {
            host.call(capability, "tasks", "propose", Json.parseToJsonElement("""{"expectedRevision":${revision - 1},"id":"plan","items":[]}""") as JsonObject)
        }.isFailure)
        assertTrue(runCatching { host.call(capability, "tasks", "dispatch", empty) }.isFailure)
        assertEquals(revision, it.snapshot.revision)
        assertFalse(it.controller.state.value.blocked)
        assertTrue(it.backend.calls.isEmpty())
    }

    @Test fun reportRequiresCurrentLeaseAndCannotImpersonateAUserOrAcceptTheTask() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        val host = host(it)
        val stale = permit(host)
        assertTrue(it.controller.authorize("root", 1))
        it.awaiting()
        val revision = it.snapshot.revision
        assertTrue(runCatching { host.call(stale, "tasks", "report", report(revision)) }.isFailure)
        val current = permit(host, attempt = 1)
        assertTrue(runCatching { host.call(current, "tasks", "report", report(revision, progress = 101)) }.isFailure)
        assertEquals(revision, it.snapshot.revision)
        assertFalse(it.controller.state.value.blocked)
        val result = host.call(current, "tasks", "report", report(revision)).jsonObject
        assertEquals(JsonPrimitive(true), result["saved"])
        assertEquals(TaskPhase.RUNNING, it.task().phase)
        assertFalse(it.task().checks.single())
        assertEquals("模型 worker：已验证的模型证据", it.task().evidence.single())
        assertTrue(it.task().audit.last().contains("模型 worker 汇报"))
        assertTrue(runCatching { host.call(current, "tasks", "report", report(revision)) }.isFailure)
        it.backend.replies.send(TaskReply("completed", "模型最终报告"))
        it.released()
        assertEquals(TaskPhase.REVIEW, it.task().phase)
        assertTrue(runCatching { host.call(current, "tasks", "report", report(it.snapshot.revision)) }.isFailure)
    }

    @Test fun invalidModelProposalDoesNotLockStorageOrReportAnotherConcurrentWriteAsItsSuccess() = taskScenario(LocalTaskDocument(tasks = listOf(
        localTask(), localTask("other"),
    ))) {
        val host = host(it)
        val capability = permit(host)
        val revision = it.snapshot.revision
        val invalid = Json.parseToJsonElement("""{"expectedRevision":$revision,"id":"plan","items":[{"id":"child","title":"子任务","requirements":"要求","acceptance":["验收"],"parentId":"other"}]}""") as JsonObject
        assertTrue(runCatching { host.call(capability, "tasks", "propose", invalid) }.isFailure)
        assertEquals(revision, it.snapshot.revision)
        assertFalse(it.controller.state.value.blocked)
        assertTrue(it.snapshot.document.proposals.isEmpty())
        assertTrue(it.controller.report("other", 20, "另外的用户操作"))
        assertTrue(runCatching { host.call(capability, "tasks", "propose", invalid) }.isFailure)
        assertTrue(it.snapshot.document.proposals.isEmpty())
    }
}
