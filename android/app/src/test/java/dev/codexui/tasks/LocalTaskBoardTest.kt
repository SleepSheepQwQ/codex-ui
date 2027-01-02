package dev.codexui.tasks

import dev.codexui.plugin.InMemoryPluginDataPersistence
import dev.codexui.plugin.PluginDataStore
import org.junit.Assert.*
import org.junit.Test

internal fun localTask(id: String = "root", parentId: String? = null) = LocalTask(
    id, "任务 $id", "原始要求 $id", listOf("验收 $id"), "ws://127.0.0.1:8787", parentId = parentId, cwd = "/work",
)

class LocalTaskBoardTest {
    private fun validate(vararg tasks: LocalTask) = TaskRules.validate(LocalTaskDocument(tasks = tasks.toList()))
    private fun rejects(block: () -> Unit) = assertTrue(runCatching(block).isFailure)

    @Test fun depthLimitsAndThirdLevelReasonsAreChecked() {
        val root = localTask()
        val first = localTask("first", "root")
        val second = localTask("second", "first")
        val third = localTask("third", "second")
        validate(root, first, second)
        rejects { validate(root, first, second, third) }
        validate(root, first, second, third.copy(thirdLevelReason = "需要独立验证兼容性"))
        rejects { validate(root, first, second, third.copy(thirdLevelReason = "理由"), localTask("fourth", "third")) }
    }

    @Test fun implicitCompletionEdgesCrossRootDependenciesAndTreeCyclesAreRejected() {
        val root = localTask()
        val child = localTask("child", "root")
        rejects { validate(root, child.copy(dependencies = listOf("root"))) }
        rejects { validate(root, child.copy(dependencies = listOf("other")), localTask("other")) }
        rejects { validate(root.copy(parentId = "child"), child) }
        rejects { validate(root, child, localTask("sibling", "root").copy(dependencies = listOf("sibling"))) }
    }

    @Test fun onlyReadyChildrenWithAcceptedDependenciesAndUnpausedAncestorsAreRunnable() {
        val root = localTask()
        val dependency = localTask("dependency", "root").copy(phase = TaskPhase.ARCHIVED)
        val child = localTask("child", "root").copy(dependencies = listOf("dependency"))
        assertFalse(TaskRules.ready(root, listOf(root, dependency, child)))
        assertTrue(TaskRules.ready(child, listOf(root, dependency, child)))
        assertFalse(TaskRules.ready(child, listOf(root.copy(phase = TaskPhase.PAUSED), dependency, child)))
        assertFalse(TaskRules.ready(child.copy(attempt = 3), listOf(root, dependency, child)))
        assertFalse(TaskRules.ready(child, listOf(root, dependency.copy(phase = TaskPhase.REVIEW), child)))
    }

    @Test fun runningIdentityAndUniqueExecutionThreadsAreRequired() {
        val active = localTask().copy(phase = TaskPhase.RUNNING, attempt = 1)
        rejects { validate(active) }
        val linked = active.copy(threadId = "thread", turnId = "turn")
        validate(linked)
        rejects { validate(linked, localTask("other").copy(phase = TaskPhase.RUNNING, attempt = 1, threadId = "thread", turnId = "second")) }
        rejects { validate(localTask().copy(turnId = "orphan")) }
    }

    @Test fun promptPreservesAncestorsAcceptedEvidenceAndFeedbackWithoutTruncating() {
        val root = localTask()
        val dependency = localTask("dependency", "root").copy(phase = TaskPhase.ARCHIVED, evidence = listOf("已验证的依赖证据"))
        val child = localTask("child", "root").copy(dependencies = listOf("dependency"), evidence = listOf("此前返工反馈"), attempt = 2)
        val prompt = TaskRules.prompt(child, listOf(root, dependency, child))
        for (value in listOf(root.requirements, child.requirements, root.acceptance.single(), "已验证的依赖证据", "此前返工反馈", "领取序号 2")) {
            assertTrue(value, prompt.contains(value))
        }
        rejects { TaskRules.prompt(child.copy(evidence = List(3) { "证".repeat(16_000) }), listOf(root, dependency, child)) }
    }

    @Test fun storeUsesCasAndDetachesInputListsFromCommittedSnapshot() {
        val persistence = InMemoryPluginDataPersistence()
        val store = LocalTaskStore(PluginDataStore(persistence))
        val acceptance = mutableListOf("保留原要求")
        val rows = mutableListOf(localTask().copy(acceptance = acceptance))
        val saved = store.write(0, LocalTaskDocument(tasks = rows))
        acceptance[0] = "偷偷修改"
        rows.clear()
        assertEquals("保留原要求", saved.tasks.single().acceptance.single())
        assertEquals(saved, LocalTaskStore(PluginDataStore(persistence)).read())
        rejects { store.write(0, LocalTaskDocument()) }
        assertEquals(saved, store.read())
    }

    @Test fun proposalsCannotNameAnUnrelatedParentEvenInImportedDocuments() {
        val root = localTask()
        val other = localTask("other")
        val proposal = TaskProposal("plan", "root", 0,
            listOf(TaskDraft("child", "子项", "要求", listOf("通过"), "other")), "model")
        rejects { TaskRules.validate(LocalTaskDocument(tasks = listOf(root, other), proposals = listOf(proposal))) }
        rejects { TaskRules.validate(LocalTaskDocument(tasks = listOf(root), proposals = listOf(proposal.copy(items = List(2) {
            TaskDraft("child", "子项", "要求", listOf("通过"), "root")
        })))) }
    }
}
