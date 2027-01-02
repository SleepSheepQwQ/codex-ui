package dev.codexui.tasks

import dev.codexui.plugin.PluginDataLimits
import dev.codexui.host.HostCaller
import dev.codexui.host.HostIdentity
import dev.codexui.host.HostRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

/** 只使用内存持久化和可控假后端；不会访问 app-server、模型或真实工作目录。 */
class TaskBoardControllerTest {
    @Test fun failedEnableMarkerPreventsReadAndAllTaskActionsUntilSuccessfulRetry() = runBlocking {
        var failMarker = true
        var markers = 0
        val harness = TaskHarness(coroutineContext, LocalTaskDocument(tasks = listOf(localTask())), PluginDataLimits()) {
            markers++
            check(!failMarker) { "启用标记提交失败" }
        }
        try {
            harness.controller.load()
            assertFalse(harness.controller.state.value.ready)
            assertTrue(harness.controller.state.value.blocked)
            assertNull(harness.controller.state.value.snapshot)
            assertFalse(harness.controller.publish(localTask("forbidden")))
            assertTrue(harness.backend.calls.isEmpty())
            failMarker = false
            harness.controller.load()
            assertTrue(harness.controller.state.value.ready)
            assertFalse(harness.controller.state.value.blocked)
            assertEquals(listOf("root"), harness.snapshot.tasks.map { it.id })
            assertEquals(2, markers)
            harness.controller.load()
            assertEquals(2, markers)
        } finally { harness.close() }
    }

    @Test fun recoverySnapshotIsNotReadyAndHostReadWaitsForDurableUnknownState() = runBlocking {
        val harness = TaskHarness(coroutineContext, LocalTaskDocument(tasks = listOf(
            localTask().copy(phase = TaskPhase.RUNNING, attempt = 1, threadId = "old-thread", turnId = "old-turn"),
        )), PluginDataLimits())
        val writeEntered = CompletableDeferred<Unit>()
        val allowWrite = CountDownLatch(1)
        harness.persistence.beforeWrite = {
            writeEntered.complete(Unit)
            check(allowWrite.await(5, TimeUnit.SECONDS)) { "恢复测试等待超时" }
        }
        try {
            val loading = async { harness.controller.load() }
            withTimeout(5_000) { writeEntered.await() }
            assertNotNull(harness.controller.state.value.snapshot)
            assertEquals(TaskPhase.RUNNING, harness.task().phase)
            assertFalse(harness.controller.state.value.ready)
            harness.controller.inspect("root")
            assertTrue(harness.backend.calls.isEmpty())
            val host = HostRuntime().also { it.install(taskHostModule(harness.controller, harness.dispatcher)) }
            val permit = host.grant(HostIdentity("reader", HostCaller.MODEL, mapOf("taskId" to "root")), setOf("tasks" to "read"))
            val read = async { host.call(permit, "tasks", "read", buildJsonObject {}) }
            yield()
            assertFalse(read.isCompleted)
            allowWrite.countDown()
            withTimeout(5_000) { loading.await(); read.await() }
            assertTrue(harness.controller.state.value.ready)
            assertEquals(TaskPhase.CHECK, harness.task().phase)
            assertEquals(TaskPhase.CHECK, harness.store.read().tasks.single().phase)
            assertTrue(harness.backend.calls.isEmpty())
        } finally {
            allowWrite.countDown()
            harness.close()
        }
    }

    @Test fun proposalsAndUserAcceptanceNeverAuthorizeDispatch() = taskScenario {
        assertTrue(it.controller.publish(localTask()))
        val proposal = TaskProposal("plan", "root", 0,
            listOf(TaskDraft("child", "子项", "原始子要求", listOf("独立验收"), "root")), "model")
        assertTrue(it.controller.propose(proposal, it.snapshot.revision))
        assertEquals(listOf("root"), it.snapshot.tasks.map { task -> task.id })
        assertEquals("pending", it.snapshot.document.proposals.single().decision)
        assertTrue(it.controller.decideProposal("plan", true))
        assertEquals(setOf("root", "child"), it.snapshot.tasks.map { task -> task.id }.toSet())
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertTrue(it.backend.calls.isEmpty())
    }

    @Test fun staleOrOutOfScopeProposalsAreRejectedWithoutLockingStorage() = taskScenario(LocalTaskDocument(tasks = listOf(localTask(), localTask("other")))) {
        val proposal = TaskProposal("plan", "root", 0,
            listOf(TaskDraft("child", "子项", "要求", listOf("通过"), "other")), "model")
        val revision = it.snapshot.revision
        assertFalse(it.controller.propose(proposal, revision))
        assertFalse(it.controller.state.value.blocked)
        assertEquals(revision, it.snapshot.revision)
        assertTrue(it.controller.propose(proposal.copy(items = proposal.items.map { draft -> draft.copy(parentId = "root") }), revision))
        assertTrue(it.controller.revise("root", "新要求", listOf("新验收"), "用户重规划"))
        assertFalse(it.controller.decideProposal("plan", true))
        assertEquals(2, it.snapshot.tasks.size)
        assertEquals("原始要求 root", it.task().revisions.single().requirements)
        assertTrue(it.backend.calls.isEmpty())
    }

    @Test fun singleDispatchNeverSelectsChildrenOrHigherPrioritySiblings() = taskScenario(
        LocalTaskDocument(tasks = listOf(localTask(), localTask("high", "root").copy(priority = 100),
            localTask("selected", "root").copy(priority = -100))),
    ) {
        val revision = it.snapshot.revision
        assertFalse(it.controller.dispatchOne("root", revision))
        assertTrue(it.backend.calls.isEmpty())
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertTrue(it.controller.dispatchOne("selected", revision))
        assertFalse(it.controller.dispatchOne("selected", revision))
        assertEquals("selected", it.awaiting().id)
        assertEquals(1, it.controller.state.value.requestLimit)
        assertEquals(1, it.controller.state.value.reserved)
        assertTrue(it.task("selected").audit.any { line -> line.contains("单项派发（版本 $revision）") })
        assertTrue(it.controller.state.value.queued.isEmpty())
        it.backend.replies.send(TaskReply("completed", "仅交付所选任务"))
        assertEquals("selected", it.released())
        assertEquals(TaskPhase.REVIEW, it.task("selected").phase)
        assertTrue(it.controller.review("selected", listOf(true), true, "独立核验"))
        yield()
        assertEquals(TaskPhase.READY, it.task("high").phase)
        assertEquals(TaskPhase.READY, it.task().phase)
        assertEquals(listOf("create:selected", "send:selected", "await:selected", "release:selected"), it.backend.calls)
    }

    @Test fun singleDispatchRejectsStaleOrBlockedSelectionsWithoutLeavingLatentAuthorization() = taskScenario(
        LocalTaskDocument(tasks = listOf(localTask(), localTask("first", "root"),
            localTask("second", "root").copy(dependencies = listOf("first")),
            localTask("full", "root").copy(audit = List(121) { "既有记录" }))),
    ) {
        val revision = it.snapshot.revision
        assertFalse(it.controller.dispatchOne("missing", revision))
        assertFalse(it.controller.dispatchOne("second", revision))
        assertFalse(it.controller.dispatchOne("full", revision))
        assertTrue(it.controller.revise("first", "更新后的要求", listOf("新条件"), "用户补充"))
        assertFalse(it.controller.dispatchOne("first", revision))
        assertEquals(0, it.controller.state.value.reserved)
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertTrue(it.backend.calls.isEmpty())
        assertTrue(it.controller.dispatchOne("first", it.snapshot.revision))
        assertEquals("first", it.awaiting().id)
        it.backend.replies.send(TaskReply("completed", "证据"))
        it.released()
        assertTrue(it.controller.review("first", listOf(true), true, "确认"))
        yield()
        assertTrue(TaskRules.ready(it.task("second"), it.snapshot.tasks))
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertEquals(1, it.backend.calls.count { call -> call.startsWith("send:") })
    }

    @Test fun singleDispatchRevokedBeforeStartDoesNotCreateOrLeaveAQueuedTask() = taskScenario(
        LocalTaskDocument(tasks = listOf(localTask())),
    ) {
        val revision = it.snapshot.revision
        assertTrue(it.controller.dispatchOne("root", revision))
        it.controller.revoke("进入后台")
        assertEquals("root", it.released())
        assertEquals(revision, it.snapshot.revision)
        assertEquals(listOf("release:root"), it.backend.calls)
        assertTrue(it.controller.state.value.queued.isEmpty())
    }

    @Test fun serialDispatchRequiresIndependentAcceptanceAndHonorsTurnBudget() = taskScenario(
        LocalTaskDocument(tasks = listOf(localTask(), localTask("child", "root"))),
    ) {
        assertTrue(it.controller.authorize("root", 1))
        assertEquals("child", it.awaiting().id)
        assertEquals(TaskPhase.READY, it.task().phase)
        it.backend.replies.send(TaskReply("completed", "子项验证证据"))
        assertEquals("child", it.released())
        assertEquals(TaskPhase.REVIEW, it.task("child").phase)
        assertFalse(it.task("child").checks.single())
        assertTrue(it.controller.review("child", listOf(true), true, "用户实际核验"))
        assertEquals(TaskPhase.ARCHIVED, it.task("child").phase)
        assertEquals(TaskPhase.READY, it.task().phase)
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertEquals(1, it.backend.calls.count { call -> call.startsWith("create:") })
        assertTrue(it.controller.authorize("root", 1))
        assertEquals("root", it.awaiting().id)
        it.backend.replies.send(TaskReply("completed", "父项集成验证证据"))
        it.released()
        assertEquals(TaskPhase.REVIEW, it.task().phase)
        assertEquals(2, it.backend.calls.count { call -> call.startsWith("create:") })
    }

    @Test fun missingDeliveryTextStopsTheBatchAndCannotBeBypassedByAnotherTask() = taskScenario(
        LocalTaskDocument(tasks = listOf(localTask(), localTask("child", "root"))),
    ) {
        assertTrue(it.controller.authorize("root", 4))
        it.awaiting()
        it.backend.replies.send(TaskReply("completed", " "))
        it.released()
        assertEquals(TaskPhase.CHECK, it.task("child").phase)
        assertFalse(it.controller.authorize("root", 1))
        assertFalse(it.controller.dispatchOne("child", it.snapshot.revision))
        assertFalse(it.controller.resume("child"))
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertEquals(1, it.backend.calls.count { call -> call.startsWith("send:") })
    }

    @Test fun unknownSendResultIsNotReplayedAndNeedsExplicitReconciliation() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        it.backend.onSend = { error("模拟确认丢失") }
        assertTrue(it.controller.authorize("root", 3))
        it.released()
        assertEquals(TaskPhase.CHECK, it.task().phase)
        assertNotNull(it.task().threadId)
        assertNull(it.task().turnId)
        assertEquals(1, it.task().attempt)
        assertFalse(it.controller.reconcile("root", "未确认停止", false))
        assertTrue(it.controller.reconcile("root", "已核对旧执行者停止及工作区未确认写入", true))
        assertEquals(TaskPhase.PAUSED, it.task().phase)
        assertTrue(it.controller.resume("root"))
        assertEquals(TaskPhase.READY, it.task().phase)
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertEquals(1, it.backend.calls.count { call -> call.startsWith("send:") })
    }

    @Test fun revokeDuringCreationPreventsSendingAndReleasesLocalBinding() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<String>()
        it.backend.onCreate = { entered.complete(Unit); finish.await() }
        assertTrue(it.controller.authorize("root", 1))
        entered.await()
        it.controller.revoke("测试撤销")
        finish.complete("known-thread")
        assertEquals("root", it.released())
        assertEquals(TaskPhase.CHECK, it.task().phase)
        assertEquals("known-thread", it.task().threadId)
        assertTrue(it.backend.calls.none { call -> call.startsWith("send:") })
    }

    @Test fun pauseDuringSendingInterruptsTheConfirmedTurnButDoesNotInventStoppedState() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<String>()
        it.backend.onSend = { entered.complete(Unit); finish.await() }
        assertTrue(it.controller.authorize("root", 1))
        entered.await()
        it.controller.pause("root")
        assertEquals(TaskPhase.STOPPING, it.task().phase)
        assertNull(it.task().turnId)
        assertTrue(it.backend.calls.none { call -> call.startsWith("interrupt:") })
        finish.complete("confirmed-turn")
        it.awaiting()
        assertEquals(TaskPhase.STOPPING, it.task().phase)
        assertEquals(1, it.backend.calls.count { call -> call == "interrupt:root" })
        it.controller.inspect("root")
        assertTrue(it.backend.calls.none { call -> call.startsWith("inspect:") })
        assertEquals(TaskPhase.STOPPING, it.task().phase)
        it.backend.replies.send(TaskReply("interrupted", null))
        it.released()
        assertEquals(TaskPhase.PAUSED, it.task().phase)
    }

    @Test fun recoveryMarksOldExecutionUnknownWithoutRestoringAuthorization() = taskScenario(LocalTaskDocument(tasks = listOf(
        localTask().copy(phase = TaskPhase.RUNNING, threadId = "old-thread", turnId = "old-turn", attempt = 1),
    ))) {
        assertEquals(TaskPhase.CHECK, it.task().phase)
        assertEquals("old-turn", it.task().turnId)
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertTrue(it.backend.calls.isEmpty())
        val revision = it.snapshot.revision
        it.controller.load()
        assertEquals(revision, it.snapshot.revision)
        it.backend.inspection = TaskInspection(true, "completed", "只读恢复的证据")
        it.controller.inspect("root")
        assertEquals(TaskPhase.REVIEW, it.task().phase)
        assertEquals(listOf("inspect:root"), it.backend.calls)
    }

    @Test fun storageFailureBeforeExternalActionLocksDispatchUntilAnExplicitReload() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        val revision = it.snapshot.revision
        it.persistence.failWrites = true
        assertTrue(it.controller.authorize("root", 1))
        it.released()
        assertTrue(it.controller.state.value.blocked)
        assertFalse(it.controller.state.value.ready)
        assertEquals(revision, it.snapshot.revision)
        assertTrue(it.backend.calls.none { call -> call.startsWith("create:") })
        assertFalse(it.controller.authorize("root", 1))
        it.persistence.failWrites = false
        it.controller.load()
        assertFalse(it.controller.state.value.blocked)
        assertTrue(it.controller.state.value.ready)
        assertEquals(TaskPhase.READY, it.task().phase)
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertTrue(it.backend.calls.none { call -> call.startsWith("create:") })
    }

    @Test fun invalidInputAndKnownCapacityFailureDoNotLockOrMutateCommittedState() = taskScenario(
        LocalTaskDocument(tasks = listOf(localTask())), PluginDataLimits(maxValueBytes = 1_500),
    ) {
        val revision = it.snapshot.revision
        assertFalse(it.controller.report("root", 101, "越界进度"))
        assertFalse(it.controller.state.value.blocked)
        assertTrue(it.controller.state.value.ready)
        assertEquals(revision, it.snapshot.revision)
        assertFalse(it.controller.report("root", 10, "a".repeat(2_000)))
        assertFalse(it.controller.state.value.blocked)
        assertEquals(revision, it.snapshot.revision)
        assertTrue(it.controller.report("root", 10, "有效备注"))
        assertEquals(10, it.task().progress)
    }

    @Test fun modelReportsRevalidateVersionAndLeaseAndKeepModelAuditIdentity() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        assertTrue(it.controller.authorize("root", 1))
        it.awaiting()
        val revision = it.snapshot.revision
        assertFalse(it.controller.reportModel("root", 0, revision, 50, "错误领取", "worker"))
        assertFalse(it.controller.reportModel("root", 1, revision - 1, 50, "旧版本", "worker"))
        assertEquals(revision, it.snapshot.revision)
        assertTrue(it.controller.reportModel("root", 1, revision, 50, "模型验证", "worker"))
        assertEquals("模型 worker：模型验证", it.task().evidence.single())
        assertTrue(it.task().audit.last().contains("模型 worker 汇报"))
        assertFalse(it.task().audit.last().contains("用户更新"))
        it.backend.replies.send(TaskReply("completed", "最终结果"))
        it.released()
        assertEquals(TaskPhase.REVIEW, it.task().phase)
        assertFalse(it.controller.reportModel("root", 1, it.snapshot.revision, 100, "已过期工人", "worker"))
    }

    @Test fun cancellingTheLocalExecutorPersistsUnknownAndReleasesItsResources() = taskScenario(LocalTaskDocument(tasks = listOf(localTask()))) {
        assertTrue(it.controller.authorize("root", 1))
        it.awaiting()
        it.job.cancel()
        withTimeout(5_000) { it.job.join() }
        assertEquals(TaskPhase.CHECK, it.task().phase)
        assertEquals("root", it.released())
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertEquals(1, it.backend.calls.count { call -> call.startsWith("send:") })
    }

    @Test fun fullAuditRecoveryStillPersistsCheckWithoutDiscardingOldRecords() = taskScenario(LocalTaskDocument(tasks = listOf(
        localTask().copy(phase = TaskPhase.RUNNING, attempt = 1, threadId = "old-thread", turnId = "old-turn", audit = List(128) { "既有审计 $it" }),
    ))) {
        assertEquals(TaskPhase.CHECK, it.task().phase)
        assertEquals(128, it.task().audit.size)
        assertEquals("既有审计 0", it.task().audit.first())
        assertFalse(it.controller.state.value.blocked)
        assertTrue(it.controller.state.value.message.contains("未追加恢复审计"))
        assertTrue(it.backend.calls.isEmpty())
    }

    @Test fun dispatchAndModelReportsReserveLifecycleAndAcceptanceRecordCapacity() = taskScenario(LocalTaskDocument(tasks = listOf(
        localTask().copy(evidence = List(14) { "既有证据 $it" }, audit = List(120) { "既有审计 $it" }),
        localTask("full").copy(audit = List(121) { "既有审计 $it" }),
    ))) {
        assertTrue(it.controller.authorize("full", 1))
        assertTrue(it.backend.calls.isEmpty())
        assertEquals(0, it.controller.state.value.reserved)
        assertTrue(it.controller.state.value.queued.isEmpty())
        assertTrue(it.controller.authorize("root", 1))
        it.awaiting()
        assertFalse(it.controller.reportModel("root", 1, it.snapshot.revision, 50, "不能占用终态证据余量", "worker"))
        it.backend.replies.send(TaskReply("completed", "保留终态证据"))
        it.released()
        assertEquals(TaskPhase.REVIEW, it.task().phase)
        assertTrue(it.controller.review("root", listOf(true), true, "保留独立验收证据"))
        assertEquals(TaskPhase.ARCHIVED, it.task().phase)
        assertEquals(16, it.task().evidence.size)
    }
}
