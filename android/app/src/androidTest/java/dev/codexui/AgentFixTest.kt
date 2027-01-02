package dev.codexui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.state.CodexViewModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 真实 Compose + 设备回环 RPC；仅使用构造的 0.180.0 fixture，不接触外部后端。 */
@RunWith(AndroidJUnit4::class)
class AgentFixTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val server = LoopbackServer()
    private lateinit var model: CodexViewModel
    private val fixture by lazy {
        InstrumentationRegistry.getInstrumentation().context.assets
            .open("agent-fix-0.180.0.json").bufferedReader().use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
    }
    private val parent get() = fixture.getValue("threadId").jsonPrimitive.content
    private val child get() = fixture.getValue("targetThreadId").jsonPrimitive.content
    private fun text(value: String) = ui.onNodeWithText(value)
    private fun icon(value: String) = ui.onNodeWithContentDescription(value)
    private fun composer() = ui.onNodeWithTag("composer")
    private fun compose(value: String) = composer().performTextReplacement(value)
    private fun json(value: String) = Json.parseToJsonElement(value)

    private fun awaitState(predicate: (ConversationState) -> Boolean) {
        ui.waitUntil(15_000) { predicate(model.state.value) }
        ui.waitForIdle()
    }

    private fun request(name: String, result: String = fixture.getValue("responses").jsonObject
        .getValue(name).jsonObject.getValue("result").toString()): JsonObject {
        val expected = fixture.getValue("requests").jsonObject.getValue(name).jsonObject
        val actual = server.reply(expected.getValue("method").jsonPrimitive.content, result)
        assertEquals(expected.getValue("params"), actual)
        return actual
    }

    private fun execute(command: String) {
        compose(command)
        icon("执行命令").assertIsEnabled().performClick()
    }

    private fun closeGoal() {
        ui.waitUntil(10_000) { ui.onAllNodes(hasText("目标")).fetchSemanticsNodes().isNotEmpty() }
        text("目标").assertIsDisplayed()
        text("关闭").performClick()
        awaitState { it.ready }
    }

    @Before
    fun connectAndOpenParent() {
        model = ui.runOnIdle { ViewModelProvider(ui.activity)[CodexViewModel::class.java] }
        ui.onNodeWithTag("endpoint").performTextReplacement(server.listen())
        text("连接").performClick()
        server.handshake()
        server.loadLists()
        awaitState { it.ready && it.models.size == 2 && it.threads.size == 1 }
        // Explicitly index only the parent; collaboration must not require the target in thread/list.
        ui.runOnIdle { model.refreshThreads() }
        server.reply("thread/list", """{"data":[{"id":"$parent","name":"示例父会话"}]}""")
        awaitState { !it.loadingThreads && it.threads.singleOrNull()?.id == parent }
        icon("打开菜单").performClick()
        ui.onNodeWithTag("drawer:对话列表").performClick()
        text("示例父会话").performClick()
        val resume = server.reply("thread/resume", """{
            "thread":{"id":"$parent","cwd":"/example"},"model":"m","reasoningEffort":"high"
        }""")
        assertEquals(json("""{"threadId":"$parent","excludeTurns":true}"""), resume)
        replyHistory(parent)
        awaitState { it.ready && it.threadId == parent }
        composer().assertIsDisplayed()
        server.assertIdle()
    }

    @After
    fun disconnect() {
        try {
            if (::model.isInitialized) ui.runOnIdle { model.disconnect() }
        } finally {
            server.close()
        }
    }

    private fun replyHistory(threadId: String) {
        val params = server.reply("thread/turns/list", """{"data":[]}""")
        assertEquals(json("""{
            "threadId":"$threadId","limit":20,"sortDirection":"desc","itemsView":"full"
        }"""), params)
    }

    private fun showCollaboration() {
        val events = fixture.getValue("events").jsonObject
        server.send(events.getValue("collabStarted").toString())
        server.send(events.getValue("collabCompleted").toString())
        server.send(events.getValue("subAgentStarted").toString())
        server.send(events.getValue("subAgentCompleted").toString())
        awaitState { state ->
            listOf("collab-example", "activity-example").all { id ->
                state.items.values.any { row -> row.id == id && row.completed }
            }
        }
        icon("展开过程").performClick()
        ui.onNode(hasText("创建子代理", substring = true)).performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("示例检查完成", substring = true)).assertIsDisplayed()
        ui.onNode(hasText("子代理已完成", substring = true)).performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("代理：/root/example", substring = true)).assertIsDisplayed()
    }

    private fun collaborationTarget() = ui.onNodeWithTag(
        "collaboration:${StreamItem.keyFor("turn-example", "collab-example")}:$child",
    )

    @Test
    fun collaborationShowsReadableSummaryAndOpensUnindexedChildWithoutLosingDraft() {
        compose("跳转时保留这份草稿")
        showCollaboration()
        assertFalse(model.state.value.allThreads.any { it.id == child })
        collaborationTarget().performScrollTo().assertIsEnabled().performClick()
        assertEquals(json("""{"threadId":"$child","excludeTurns":true}"""),
            server.reply("thread/resume", """{"thread":{"id":"$child","cwd":"/example"}}"""))
        replyHistory(child)
        awaitState { it.ready && it.threadId == child }
        composer().assertTextContains("跳转时保留这份草稿")
        server.assertIdle()
    }

    @Test
    fun failedCollaborationOpenRetainsParentHistoryAndDraftWithoutRetry() {
        compose("父会话草稿")
        showCollaboration()
        collaborationTarget().performScrollTo().performClick()
        assertEquals(json("""{"threadId":"$child","excludeTurns":true}"""), server.reject("thread/resume"))
        awaitState { it.ready && it.connectionMessage != null }
        assertEquals(parent, model.state.value.threadId)
        assertTrue(model.state.value.items.values.any { it.id == "collab-example" })
        composer().assertTextContains("父会话草稿")
        server.assertIdle()

        // A corrected event with a path-shaped ID must remove this item's navigation,
        // even though a separate, valid subAgentActivity target is still visible.
        val invalidId = "/invalid/child"
        server.send(fixture.getValue("events").jsonObject.getValue("collabCompleted")
            .toString().replace(child, invalidId))
        awaitState { state ->
            state.items[StreamItem.keyFor("turn-example", "collab-example")]
                ?.collaboration?.navigationAllowed == false
        }
        collaborationTarget().assertDoesNotExist()
        ui.onNodeWithTag("collaboration:${StreamItem.keyFor("turn-example", "collab-example")}:$invalidId")
            .assertDoesNotExist()
        assertEquals(parent, model.state.value.threadId)
        composer().assertTextContains("父会话草稿")
        server.assertIdle()
    }

    @Test
    fun goalCommandsUseExactRpcAndRequireConfirmationBeforeSetAndResume() {
        execute("/goal")
        request("goalGet")
        closeGoal()

        execute("/goal 完成示例检查")
        text("确认执行").assertIsDisplayed()
        server.assertIdle()
        text("确认执行").performClick()
        request("goalSet")
        closeGoal()

        execute("/goal pause")
        request("goalPause")
        closeGoal()

        execute("/goal resume")
        text("确认执行").assertIsDisplayed()
        server.assertIdle()
        text("确认执行").performClick()
        request("goalResume")
        closeGoal()

        execute("/goal clear")
        request("goalClear")
        closeGoal()
        assertEquals(parent, model.state.value.threadId)
        server.assertIdle()
    }

    @Test
    fun failedGoalAndUnknownCommandsKeepDraftAndNeverFallThroughToTurnStart() {
        execute("/goal 完成示例检查")
        text("确认执行").performClick()
        val expected = fixture.getValue("requests").jsonObject.getValue("goalSet").jsonObject.getValue("params")
        assertEquals(expected, server.reject("thread/goal/set"))
        awaitState { it.ready && it.connectionMessage != null }
        composer().assertTextContains("/goal 完成示例检查")
        assertEquals(parent, model.state.value.threadId)
        server.assertIdle()

        compose("/unknown-agent-command")
        icon("执行命令").assertIsNotEnabled()
        composer().assertTextContains("/unknown-agent-command")
        ui.waitForIdle()
        server.assertIdle()
    }

    @Test
    fun compactAliasesSendExactlyOneCompactRpcAndUnsupportedCliCommandsPreserveDraft() {
        for (command in listOf("/compress", "/comprss")) {
            execute(command)
            request("compact")
            awaitState { it.ready && it.threadId == parent }
            icon("执行命令").assertDoesNotExist()
            server.assertIdle()
        }
        for (command in listOf("/clean", "/review  保留\n  参数", "/compress extra")) {
            compose(command)
            icon("执行命令").assertIsNotEnabled()
            composer().performImeAction()
            ui.waitForIdle()
            composer().assertTextEquals(command)
            server.assertIdle()
        }
    }

    @Test
    fun compactAndForkUseFixedRpcAndForkReadsOnlyReturnedNewThread() {
        execute("/compact")
        request("compact")
        awaitState { it.ready }
        assertEquals(parent, model.state.value.threadId)
        server.assertIdle()

        val current = model.state.value
        execute("/fork")
        val fork = server.reply("thread/fork", """{
            "thread":{"id":"$child","name":"示例分支","cwd":"/example"},
            "model":"m","reasoningEffort":"high"
        }""")
        val expected = kotlinx.serialization.json.buildJsonObject {
            put("threadId", kotlinx.serialization.json.JsonPrimitive(parent))
            put("excludeTurns", kotlinx.serialization.json.JsonPrimitive(true))
            put("deferGoalContinuation", kotlinx.serialization.json.JsonPrimitive(true))
            current.model?.let { put("model", kotlinx.serialization.json.JsonPrimitive(it)) }
            current.effort?.let { effort -> put("config", kotlinx.serialization.json.buildJsonObject {
                put("model_reasoning_effort", kotlinx.serialization.json.JsonPrimitive(effort))
            }) }
        }
        assertEquals(expected, fork)
        assertEquals(json("""{"threadId":"$child","excludeTurns":true}"""),
            server.reply("thread/resume", """{"thread":{"id":"$child","cwd":"/example"}}"""))
        replyHistory(child)
        awaitState { it.ready && it.threadId == child }
        server.assertIdle()
    }

    @Test
    fun failedCompactAndForkKeepCommandDraftAndParentWithoutReplay() {
        for ((command, method) in listOf("/compact" to "thread/compact/start",
            "/comprss" to "thread/compact/start", "/fork" to "thread/fork")) {
            execute(command)
            val params = server.reject(method)
            assertEquals(parent, params.getValue("threadId").jsonPrimitive.content)
            awaitState { it.ready && it.connectionMessage != null }
            assertEquals(parent, model.state.value.threadId)
            composer().assertTextContains(command)
            server.assertIdle()
        }
    }

    @Test
    fun goalTouchCompletionAndImeGoAcceptLeadingWhitespaceButNeverSendUnknownMultiline() {
        compose("/go")
        icon("执行命令").assertIsNotEnabled()
        ui.onNodeWithTag("command:/goal").assertIsDisplayed().performClick()
        composer().assertTextEquals("/goal ")
        server.assertIdle()
        icon("执行命令").assertIsEnabled().performClick()
        request("goalGet")
        closeGoal()

        compose("  \t/goal")
        composer().performImeAction()
        request("goalGet")
        closeGoal()

        val unknown = "  /unknown-agent-command\n这不是发给模型的提示"
        compose(unknown)
        icon("执行命令").assertIsNotEnabled()
        composer().performImeAction()
        ui.waitForIdle()
        composer().assertTextEquals(unknown)
        assertEquals(parent, model.state.value.threadId)
        server.assertIdle()
    }

    @Test
    fun cancellingGoalSetAndResumeSendsNoRpcAndKeepsExactDraft() {
        for (command in listOf("/goal 尚未确认的目标", "/goal resume")) {
            execute(command)
            text("确认执行").assertIsDisplayed()
            server.assertIdle()
            text("取消").performClick()
            awaitState { it.ready }
            text("确认执行").assertDoesNotExist()
            composer().assertTextEquals(command)
            assertEquals(parent, model.state.value.threadId)
            server.assertIdle()
        }
    }
}
