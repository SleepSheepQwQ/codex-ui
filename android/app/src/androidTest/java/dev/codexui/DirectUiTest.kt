package dev.codexui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.View
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.codexui.domain.ConversationState
import dev.codexui.plugin.PluginDefinition
import dev.codexui.plugin.SharedPreferencesPluginStore
import dev.codexui.state.CodexViewModel
import dev.codexui.ui.AppContent
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.settings.DisplayLayout
import dev.codexui.ui.settings.DisplayScale
import dev.codexui.ui.settings.Element
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

@RunWith(AndroidJUnit4::class)
class DirectUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val server = LoopbackServer()
    private lateinit var model: CodexViewModel

    private fun awaitState(predicate: (ConversationState) -> Boolean) {
        ui.waitUntil(15_000) { predicate(model.state.value) }
        ui.waitForIdle()
    }

    private fun icon(description: String) = ui.onNodeWithContentDescription(description)
    private fun text(value: String) = ui.onNodeWithText(value)
    private fun rendered(value: String) {
        ui.waitUntil(10_000) { ui.onAllNodes(hasText(value)).fetchSemanticsNodes().size == 1 }
        text(value).assertIsDisplayed()
    }
    private fun compose(message: String) =
        ui.onNodeWithTag("composer").performTextReplacement(message)
    private fun drawer(label: String) = ui.onNodeWithTag("drawer:$label")
    private fun openDrawer() {
        icon("打开菜单").performClick()
    }
    private fun navigate(label: String) {
        openDrawer()
        drawer(label).performClick()
    }

    @Before
    fun connect() {
        val activity = ui.activity
        model = ui.runOnIdle { ViewModelProvider(activity)[CodexViewModel::class.java] }
        val endpoint = server.listen()
        ui.onNodeWithTag("endpoint").performTextReplacement(endpoint)
        compose("hello")
        icon("发送").assertIsNotEnabled()
        text("连接").performClick()
        server.handshake()
        server.loadLists()
        awaitState { it.ready && it.models.size == 2 && it.threads.size == 1 }
        icon("发送").assertIsEnabled()
        assertNull(model.state.value.threadId)
    }

    @After
    fun disconnect() {
        try {
            if (::model.isInitialized) ui.runOnIdle { model.disconnect() }
        } finally {
            server.close()
        }
    }

    private fun startTurn(selected: Boolean = false): JsonObject {
        icon("发送").performClick()
        val reply = if (selected) {
            """{"thread":{"id":"t","cwd":"/example"},"model":"m","reasoningEffort":"high"}"""
        } else """{"thread":{"id":"t","cwd":"/example"}}"""
        val create = server.reply("thread/start", reply)
        if (selected) {
            assertEquals("m", create.getValue("model").jsonPrimitive.content)
            val config = create.getValue("config").jsonObject
            assertEquals("high", config.getValue("model_reasoning_effort").jsonPrimitive.content)
        }
        val params = server.startTurn()
        assertEquals("t", params.getValue("threadId").jsonPrimitive.content)
        assertEquals("hello", params.getValue("input").jsonArray.single().jsonObject["text"]?.jsonPrimitive?.content)
        awaitState { it.ready && it.turnId == "r" }
        icon("中断").assertIsEnabled()
        return params
    }

    @Test
    fun newThreadsRemainVisibleBeforeIndexing() {
        for (id in listOf("A", "B")) {
            if (id == "A") {
                openDrawer()
                // Two activations in one dispatch must still produce just one thread/start.
                drawer("新建对话").performSemanticsAction(SemanticsActions.OnClick) { click ->
                    click()
                    click()
                }
            } else navigate("新建对话")
            server.reply("thread/start", """{"thread":{"id":"$id","name":"Local $id","cwd":"/example"}}""")
            server.reply("thread/list", """{"data":[{"id":"t","name":"Device history"}]}""")
            awaitState { it.ready && !it.loadingThreads && it.threadId == id }
            server.assertIdle()
        }
        navigate("对话列表")
        text("Device history").assertIsDisplayed()
        ui.onNodeWithTag("threadTitle:B").assertIsDisplayed()
        ui.onNodeWithTag("threadTitle:A").assertIsDisplayed()
        text("新建对话 · 2").assertIsDisplayed()
        text("已就绪 · 1").assertIsDisplayed()
        ui.onNodeWithTag("threadCheck:A").assertDoesNotExist()
        text("Local A").performClick()
        server.reject("thread/resume")
        awaitState { it.ready && it.connectionMessage != null }
        text("Local A").performClick()
        val resume = server.reply("thread/resume", """{"thread":{"id":"A"}}""")
        assertEquals("A", resume.getValue("threadId").jsonPrimitive.content)
        server.reply("thread/turns/list", """{"data":[]}""")
        awaitState { it.ready && it.threadId == "A" }
        ui.onNodeWithTag("composer").assertTextContains("hello")

        server.restart()
        server.handshake()
        server.reply("thread/resume", """{"thread":{"id":"A"}}""")
        server.reply("thread/turns/list", """{"data":[]}""")
        server.loadLists()
        awaitState { it.ready && it.models.isNotEmpty() && !it.loadingThreads }
        navigate("对话列表")
        text("新建对话 · 2").assertIsDisplayed()
        ui.onNodeWithTag("threadTitle:A").performTouchInput { longClick() }
        ui.onNodeWithTag("threadCheck:A").assertIsOn()
        icon("会话操作").performClick()
        text("刷新").performClick()
        val rows = (1..60).joinToString(",") { """{"id":"old-$it"}""" }
        server.reply("thread/list", """{"data":[$rows],"nextCursor":"p2"}""")
        awaitState { !it.loadingThreads && it.threadsCursor == "p2" && it.threads.size == 60 }
        val list = ui.onNodeWithTag("threadList")
        // Address off-screen items by stable lazy keys. Searching each viewport
        // by text can traverse semantics while the next rows are being laid out.
        list.performScrollToKey("more")
        text("加载更多会话").assertIsDisplayed().assertIsEnabled().performClick()
        server.reply("thread/list", """{"data":[{"id":"A","name":"Server A"},{"id":"A"}]}""")
        awaitState { !it.loadingThreads && it.threadsCursor == null }
        text("新建对话 · 1").assertIsNotDisplayed()
        text("old-60").assertIsDisplayed()
        list.performScrollToKey("thread:A")
        text("Server A").assertIsDisplayed()
        ui.onNodeWithTag("threadCheck:A").assertIsOn()
        assertEquals(setOf("A"), model.state.value.checkedThreads)
        assertEquals("A", model.state.value.threadId)
        list.performScrollToIndex(0)
        text("新建对话 · 1").assertIsDisplayed()
        text("Local B").assertIsDisplayed()
        text("已就绪 · 61").assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun longPressSelectsWithoutOpeningAndScrollingKeepsTheSameIds() {
        navigate("对话列表")
        icon("会话操作").performClick()
        text("刷新").performClick()
        val rows = (1..200).joinToString(",") { """{"id":"row-$it","cwd":"/example"}""" }
        server.reply("thread/list", """{"data":[$rows]}""")
        awaitState { !it.loadingThreads && it.threads.size == 200 }
        val list = ui.onNodeWithTag("threadList")
        val title = ui.onNodeWithTag("threadTitle:row-1")
        val check = ui.onNodeWithTag("threadCheck:row-1")
        check.assertDoesNotExist()
        // Observe ordinary browsing separately from the selection checks. Do
        // not make a timing threshold on a shared CI emulator a release gate.
        val window = ui.activity.window
        val frames = Collections.synchronizedList(mutableListOf<Long>())
        var droppedReports = 0
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
            droppedReports += dropped
            val duration = frame.getMetric(FrameMetrics.TOTAL_DURATION)
            if (duration > 0 && frame.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) frames.add(duration)
        }
        ui.runOnIdle { window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
        try {
            // Compose advances gestures on a virtual clock. The window reports
            // real frames asynchronously, sometimes after the next gesture.
            repeat(6) {
                // threadList includes outer padding. Start inside the scrollable
                // viewport rather than injecting DOWN at its very edge.
                list.performTouchInput { swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f) }
                if (it == 0) title.assertIsNotDisplayed()
                list.performTouchInput { swipeDown(startY = bottom * 0.2f, endY = bottom * 0.8f) }
            }
            ui.waitUntil(5_000) { frames.size >= 3 }
        } finally {
            ui.runOnIdle {
                window.removeOnFrameMetricsAvailableListener(listener)
                val sorted = frames.sorted()
                val p95 = sorted.getOrNull((sorted.size * 95 - 1) / 100)?.div(1000) ?: -1
                Log.i("CodexUiHistory", "rows=200 frames=${frames.size} p95Us=$p95 droppedReports=$droppedReports")
            }
        }
        list.performScrollToIndex(0)
        val before = title.fetchSemanticsNode().boundsInRoot
        title.performTouchInput { longClick() }
        check.assertIsOn()
        val after = title.fetchSemanticsNode().boundsInRoot
        assertTrue(after.left > before.left)
        assertEquals(before.right, after.right, 1f)
        ui.onNodeWithTag("threadTitle:row-2").performClick()
        for (index in listOf(100, 201, 80, 0)) list.performScrollToIndex(index)
        check.assertIsOn()
        assertEquals(setOf("row-1", "row-2"), model.state.value.checkedThreads)
        icon("退出多选").performClick()
        check.assertDoesNotExist()
        assertEquals(before.left, title.fetchSemanticsNode().boundsInRoot.left, 1f)
        title.performTouchInput { longClick() }
        check.performClick()
        check.assertDoesNotExist()
        assertNull(model.state.value.threadId)
        server.assertIdle()
    }

    @Test
    fun crossSectionSelectionStaysPutDuringChatDeltas() {
        navigate("新建对话")
        server.reply("thread/start", """{"thread":{"id":"fresh","name":"Pending"}}""")
        server.reply("thread/list", """{"data":[{"id":"t","name":"Indexed"}]}""")
        awaitState { it.ready && !it.loadingThreads && it.threadId == "fresh" }
        icon("发送").performClick()
        server.reply("turn/start", """{"turn":{"id":"r","status":"inProgress"}}""")
        awaitState { it.ready && it.turnId == "r" }
        navigate("对话列表")
        val pending = ui.onNodeWithTag("threadTitle:fresh")
        val indexed = ui.onNodeWithTag("threadTitle:t")
        assertTrue(indexed.fetchSemanticsNode().boundsInRoot.height >= 48f * ui.activity.resources.displayMetrics.density - 1f)
        pending.performTouchInput { longClick() }
        indexed.performClick()
        val before = indexed.fetchSemanticsNode().boundsInRoot
        repeat(30) {
            server.send("""{"method":"item/agentMessage/delta","params":{
                "threadId":"fresh","turnId":"r","itemId":"reply","delta":"x"}}""")
        }
        awaitState { it.lastAgentText == "x".repeat(30) }
        assertEquals(before, indexed.fetchSemanticsNode().boundsInRoot)
        pending.assertTextContains("Pending")
        indexed.assertTextContains("Indexed")
        ui.onNodeWithTag("threadCheck:fresh").assertIsOn()
        ui.onNodeWithTag("threadCheck:t").assertIsOn()
        assertEquals(setOf("fresh", "t"), model.state.value.checkedThreads)
        icon("退出多选").performClick()
        icon("返回对话").performClick()
        text("x".repeat(30)).assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun streamingActivityAttachesBelowReplyAndCollapsesWithoutLosingOutput() {
        startTurn()
        server.send("""{"method":"item/reasoning/summaryTextDelta","params":{
            "threadId":"t","turnId":"r","itemId":"a","delta":"Short summary"}}""")
        awaitState { it.items.size == 1 }
        val strip = ui.onNodeWithTag("activityToggleAll")
        strip.assertIsDisplayed()
        text("Short summary").assertDoesNotExist()
        server.send("""{"method":"item/completed","params":{"threadId":"t","turnId":"r",
            "item":{"id":"cmd","type":"commandExecution","command":"echo demo",
            "aggregatedOutput":"result line","status":"failed"}}}""")
        server.sendFixture("fileStarted")
        server.sendFixture("completed")
        awaitState { it.lastTurnStatus == "completed" && it.items.size == 4 }
        ui.onNodeWithTag("activitySegment:0").assertTextContains("文件变更")
        ui.onNodeWithTag("activitySegment:1").assertTextContains("命令")
        ui.onNodeWithTag("activitySegment:2").assertTextContains("推理")
        ui.onNodeWithContentDescription("命令 · 失败").assertIsDisplayed()
        text("1 项失败").assertIsDisplayed()
        text("回合失败").assertDoesNotExist()
        text("echo demo").assertDoesNotExist()
        val reply = text("hello!").fetchSemanticsNode().boundsInRoot
        assertTrue(strip.fetchSemanticsNode().boundsInRoot.top >= reply.bottom)
        strip.performClick()
        text("Short summary").assertIsDisplayed()
        text("echo demo").assertIsDisplayed()
        text("/example/a.txt").assertIsDisplayed()
        text("查看输出").performClick()
        text("result line").assertIsDisplayed()
        strip.performClick()
        text("result line").assertDoesNotExist()
        text("hello!").assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun openOutputFollowsStreamingReplyAndShowsTurnInterruption() {
        startTurn()
        server.send("""{"method":"item/commandExecution/outputDelta","params":{
            "threadId":"t","turnId":"r","itemId":"cmd","delta":"first"}}""")
        awaitState { it.items.values.singleOrNull()?.output == "first" }
        val strip = ui.onNodeWithTag("activityToggleAll")
        strip.performClick()
        text("查看输出").performClick()
        text("first").assertIsDisplayed()
        server.sendFixture("delta")
        server.send("""{"method":"item/commandExecution/outputDelta","params":{
            "threadId":"t","turnId":"r","itemId":"cmd","delta":" second"}}""")
        awaitState { it.lastAgentText == "hello" && it.items.values.first().output == "first second" }
        text("hello").assertIsDisplayed()
        text("first second").assertIsDisplayed()
        server.send("""{"method":"item/agentMessage/delta","params":{
            "threadId":"t","turnId":"r","itemId":"i","delta":" **世界**"}}""")
        awaitState { it.lastAgentText == "hello **世界**" }
        rendered("hello 世界")
        text("first second").assertIsDisplayed()
        strip.performClick()
        server.send("""{"method":"turn/completed","params":{"threadId":"t",
            "turn":{"id":"r","status":"interrupted","items":[
            {"type":"agentMessage","id":"i","text":"hello **修正**"}]}}}""")
        awaitState { !it.busy }
        rendered("hello 修正")
        text("hello 世界").assertDoesNotExist()
        assertEquals("hello **修正**", model.state.value.lastAgentText)
        text("回合已中断").assertIsDisplayed()
        text("first second").assertDoesNotExist()
        strip.performClick()
        text("first second").assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun drawerRoundTripKeepsOutputOpenWhileReplyArrives() {
        startTurn()
        fun output(delta: String) = server.send("""{"method":"item/commandExecution/outputDelta","params":{
            "threadId":"t","turnId":"r","itemId":"cmd","delta":"$delta"}}""")
        output("before")
        awaitState { it.items.values.singleOrNull()?.output == "before" }
        ui.onNodeWithTag("activitySegment:0").performClick()
        text("查看输出").performClick()
        text("before").assertIsDisplayed()

        navigate("设置")
        text("显示与布局").assertIsDisplayed()
        server.sendFixture("delta")
        output(" after")
        awaitState { it.lastAgentText == "hello" && it.items.values.first().output == "before after" }
        icon("返回对话").performClick()
        text("hello").assertIsDisplayed()
        text("收起输出").assertIsDisplayed()
        text("before after").assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun previewOpensBeforeDataAndIgnoresLateResponses() {
        navigate("对话列表")
        val title = text("只读预览 · 最近 3 个回合")
        // Finish entering history before freezing the clock for the preview tap.
        val preview = text("预览").assertIsDisplayed().assertIsEnabled()
        ui.mainClock.autoAdvance = false
        try {
            preview.performSemanticsAction(SemanticsActions.OnClick)
            ui.mainClock.advanceTimeByFrame()
            val window = ui.assertInstantWindow(title)
            text("正在加载预览…").assertIsDisplayed()
            text("暂无消息").assertDoesNotExist()
            text("关闭").performClick()
            ui.mainClock.advanceTimeByFrame()
            title.assertDoesNotExist()
            ui.assertWindowRemoved(window)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", """{"data":[]}""")
        awaitState { it.ready }
        title.assertDoesNotExist()
        text("Device history").assertIsDisplayed()

        text("预览").performClick()
        server.reject("thread/read")
        awaitState { it.ready }
        text("正在加载预览…").assertDoesNotExist()
        text("预览读取失败，请关闭后重试。").assertIsDisplayed()
        text("关闭").performClick()
        text("预览").performClick()
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", """{"data":[]}""")
        awaitState { it.ready }
        text("暂无消息").assertIsDisplayed()
        text("关闭").performClick()
        icon("返回对话").performClick()
        ui.onNodeWithTag("composer").assertTextContains("hello")
        assertNull(model.state.value.threadId)
        server.assertIdle()
    }

    @Test
    fun toolResultsMatchInPreviewResumeAndLiveCorrections() {
        fun command(id: String, status: String) =
            """{"id":"$id","type":"commandExecution","command":"run $id","status":"$status"}"""
        val history = """{"data":[{"id":"r","status":"inProgress","items":[
            ${command("a", "failed")},${command("b", "completed")},${command("c", "inProgress")}]}]}"""
        fun checkMixed() {
            rendered("1 项失败 · 1 项进行中")
            text("回合失败").assertDoesNotExist()
            icon("命令 ×2 · 1 项进行中 · 1 项已完成").assertIsDisplayed()
            val toggle = ui.onNodeWithTag("activityToggleAll")
            toggle.performClick()
            text("命令 · 失败").assertIsDisplayed()
            text("命令 · 已完成").assertIsDisplayed()
            text("命令 · 进行中").assertIsDisplayed()
            toggle.performClick()
        }
        navigate("对话列表")
        text("预览").performClick()
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", history)
        checkMixed()
        text("关闭").performClick()
        assertNull(model.state.value.threadId)
        text("Device history").performClick()
        server.reply("thread/resume", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", history)
        awaitState { it.ready && it.turnId == "r" }
        checkMixed()

        fun complete(id: String, status: String) {
            server.send("""{"method":"item/completed","params":{"threadId":"t","turnId":"r",
                "item":${command(id, status)}}}""")
        }
        repeat(2) { complete("b", "failed") }
        rendered("2 项失败 · 1 项进行中")
        complete("a", "completed")
        rendered("1 项失败 · 1 项进行中")
        complete("b", "completed")
        rendered("1 项进行中")
        complete("c", "completed")
        awaitState { it.items.values.all { item -> item.status == "completed" } }
        text("1 项进行中").assertDoesNotExist()
        icon("命令 ×3 · 已完成").assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun previewAndResumeShowFailedTurnWithoutSharingExpansion() {
        val history = """{"data":[{"id":"past","status":"failed","items":[
            {"id":"cmd","type":"commandExecution","command":"demo","status":"completed","aggregatedOutput":"ok"},
            {"id":"reply","type":"agentMessage","text":"saved **reply**"}]}],"nextCursor":"older"}"""
        navigate("对话列表")
        text("预览").performClick()
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", history)
        awaitState { it.ready }
        rendered("saved reply")
        text("回合失败").assertIsDisplayed()
        text("demo").assertDoesNotExist()
        ui.onNodeWithTag("activitySegment:0").performClick()
        text("查看输出").performClick()
        text("ok").assertIsDisplayed()
        text("关闭").performClick()
        assertNull(model.state.value.threadId)
        assertTrue(model.state.value.items.isEmpty())
        text("Device history").performClick()
        server.reply("thread/resume", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", history)
        awaitState { it.ready && it.threadId == "t" }
        rendered("saved reply")
        text("回合失败").assertIsDisplayed()
        text("demo").assertDoesNotExist()
        ui.onNodeWithTag("activitySegment:0").performClick()
        text("命令 · 已完成").assertIsDisplayed()
        text("ok").assertDoesNotExist()
        ui.onNodeWithTag("composer").assertTextContains("hello")

        // Even the same thread, turn and tool IDs must start collapsed in a preview.
        text("查看输出").performClick()
        text("ok").assertIsDisplayed()
        navigate("对话列表")
        text("预览").performClick()
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", history)
        awaitState { it.ready }
        text("回合失败").assertIsDisplayed()
        text("demo").assertDoesNotExist()
        text("关闭").performClick()
        icon("返回对话").performClick()
        text("ok").assertIsDisplayed()
        ui.onNodeWithTag("activityToggleAll").performClick()
        text("加载更早回合").performScrollTo().performClick()
        server.reply("thread/turns/list", """{"data":[{"id":"older","status":"completed","items":[
            {"id":"reply","type":"agentMessage","text":"# Older reply"}]}]}""")
        awaitState { it.historyCursor == null && it.items.size == 3 }
        ui.onNodeWithTag("conversation").performScrollToIndex(1)
        rendered("Older reply")
        ui.onNodeWithTag("composer").assertTextContains("hello")
        server.assertIdle()
    }

    @Test
    fun compactComposerKeepsInputAndTurnActionsReachable() {
        // Keep the connected mock session but don't change saved display preferences.
        val scale = DisplayScale().withControls(80).withLocal(Element.INPUT, 80).withLocal(Element.SEND, 80)
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    Box(Modifier.width(280.dp)) {
                        DisplayLayout(scale) { AppContent(model, openDisplay = {}) }
                    }
                }
            }
        }
        val input = ui.onNodeWithTag("composer")
        val target = 48f * ui.activity.resources.displayMetrics.density
        fun checkTargets(action: String) {
            val field = input.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val button = icon(action).assertIsEnabled().fetchSemanticsNode().boundsInRoot
            for (bounds in listOf(field, button)) {
                assertTrue("Too small: $bounds", bounds.width >= target - 1f && bounds.height >= target - 1f)
            }
            assertTrue(field.right <= button.left)
        }

        compose("hello")
        checkTargets("发送")
        startTurn()
        checkTargets("中断")
        compose("more")
        checkTargets("插话")
        compose("")
        icon("中断").performTouchInput { click(Offset(2f, center.y)) }
        val interrupt = server.reply("turn/interrupt", "{}")
        assertEquals("r", interrupt.getValue("turnId").jsonPrimitive.content)
        server.assertIdle()
    }

    @Test
    fun displayScaleCanBePreviewedSavedCancelledAndResetWithoutReconnecting() {
        val store = ui.activity.getSharedPreferences("display_scale", android.content.Context.MODE_PRIVATE)
        fun open() {
            navigate("设置")
            text("显示与布局").performClick()
        }
        fun setScale(tag: String, value: Float) {
            ui.onNodeWithTag(tag).performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(value) }
        }
        open()
        ui.onNodeWithTag("markdownToggle").assertIsOn().performClick()
        setScale("globalScale", 90f)
        setScale("localScale", 120f)
        text("局部比例 · 120%").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("saveScale").performClick()
        assertEquals(90, store.getInt("controls", -1))
        assertEquals(120, store.getInt("REPLY", -1))
        assertEquals(0, store.getInt("renderMarkdown", -1))
        text("显示与布局").performClick()
        text("全部还原").performClick()
        text("取消").performClick()
        text("显示与布局").performClick()
        text("全局比例 · 90%").performScrollTo().assertIsDisplayed()
        assertEquals(0, store.getInt("renderMarkdown", -1))
        text("全部还原").performClick()
        ui.onNodeWithTag("markdownToggle").performScrollTo().assertIsOn()
        ui.onNodeWithTag("saveScale").performClick()
        assertEquals(100, store.getInt("controls", -1))
        assertEquals(1, store.getInt("renderMarkdown", -1))
        assertTrue(!store.contains("REPLY"))
        icon("返回对话").performClick()
        ui.onNodeWithTag("composer").assertTextContains("hello")
        server.assertIdle()
    }

    @Test
    fun sideDrawerRoutesPagesAndBackPreservesDraftAndRequests() {
        compose("draft")
        val input = ui.onNodeWithTag("composer")
        input.performClick().assertIsFocused()
        icon("连接状态：已连接").assertIsDisplayed()
        openDrawer()
        text("已连接").assertIsDisplayed()
        drawer("连接管理").assertIsDisplayed()
        // The focused editor can also expose a separate cursor-handle root.
        ui.onNode(isRoot() and hasAnyDescendant(hasTestTag("drawer")))
            .performTouchInput { click(Offset(width - 4f, center.y)) }
        drawer("连接管理").assertDoesNotExist()
        ui.onNodeWithTag("drawerScrim").assertDoesNotExist()
        input.assertIsFocused().assertTextContains("draft")
        server.assertIdle()

        openDrawer()
        drawer("连接管理").assertIsDisplayed().performClick()
        text("断开连接").assertIsDisplayed()
        openDrawer()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        drawer("设置").assertDoesNotExist()
        ui.onNodeWithTag("drawerScrim").assertDoesNotExist()
        text("断开连接").assertIsDisplayed()

        openDrawer()
        drawer("设置").performClick()
        text("显示与布局").assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithTag("composer").assertTextContains("draft")

        compose("hello")
        startTurn()
        server.sendFixture("approval")
        awaitState { it.requests.size == 1 }
        // Only questions have a "later" button. Back dismisses this dialog
        // without submitting a decision and leaves the request inline.
        val dialog = ui.assertInstantWindow(text("pwd"))
        // Track both windows: a resumed Activity can still have no input focus.
        val activity = ui.activity
        fun awaitFocus(onDialog: Boolean) {
            try {
                ui.waitUntil(10_000) {
                    ui.runOnUiThread {
                        dialog.hasWindowFocus() == onDialog && activity.hasWindowFocus() != onDialog
                    }
                }
            } finally {
                ui.runOnUiThread {
                    Log.i("CodexUiD8", "approval expectedDialogFocus=$onDialog " +
                        "dialogFocus=${dialog.hasWindowFocus()} attached=${dialog.isAttachedToWindow} " +
                        "activityFocus=${activity.hasWindowFocus()}")
                }
            }
        }
        awaitFocus(onDialog = true)
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitFocus(onDialog = false)
        ui.waitForIdle()
        text("pwd").assertDoesNotExist()
        ui.assertWindowRemoved(dialog)
        text("命令审批 · 1 项待处理").assertIsDisplayed()
        server.assertIdle()
        openDrawer()
        drawer("插件").assertIsDisplayed()
        server.sendFixture("delta")
        awaitState { it.lastAgentText == "hello" }
        drawer("插件").performClick()
        text("插件脚本").assertIsDisplayed()
        text("命令审批 · 1 项待处理").assertIsDisplayed()

        icon("返回对话").performClick()
        input.assertIsDisplayed()
        text("hello").assertIsDisplayed()
        text("命令审批 · 1 项待处理").assertIsDisplayed().performClick()
        val reopened = ui.assertInstantWindow(text("pwd"))
        text("pwd").performTouchInput { click() }
        text("拒绝").assertIsDisplayed()
        ui.onNodeWithTag("dialogScrim").performTouchInput { click(Offset(5f, center.y)) }
        text("pwd").assertDoesNotExist()
        ui.assertWindowRemoved(reopened)
        text("命令审批 · 1 项待处理").assertIsDisplayed()
        assertEquals(1, model.state.value.requests.size)
        server.assertIdle()
    }

    @Test
    fun implicitAndPluginStartsSurviveEmptyAndFailedRefreshes() {
        icon("发送").performClick()
        server.reply("thread/start", """{"thread":{"id":"implicit"}}""")
        assertEquals("implicit", server.startTurn().getValue("threadId").jsonPrimitive.content)
        awaitState { it.ready && !it.loadingThreads && it.turnId == "r" }
        server.send("""{"method":"turn/completed","params":{"threadId":"implicit",
            "turn":{"id":"r","status":"completed","items":[]}}}""")
        awaitState { !it.busy }
        ui.runOnIdle {
            val plugin = PluginDefinition("mock-start", "test", code = "return await api.newThread({});")
            model.savePlugin(plugin)
            model.runPlugin(plugin)
        }
        server.reply("thread/start", """{"thread":{"id":"plugin","name":" "}}""")
        server.reject("thread/list")
        awaitState { it.ready && !it.loadingThreads && it.connectionMessage != null }
        navigate("对话列表")
        text("新建对话 · 2").assertIsDisplayed()
        text("已就绪 · 0").assertIsDisplayed()
        text("暂无历史会话").assertDoesNotExist()
        text("新对话 · implicit").assertIsDisplayed()
        text("新对话 · plugin").performClick()
        ui.onNodeWithTag("composer").assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun selectModelSaveAndRunPlugin() {
        navigate("设置")
        text("模型：base").performClick()
        text("m").performClick()
        text("推理强度：low").performClick()
        text("high").performClick()
        navigate("插件")
        val script = """return "check-" + ctx.model + "-" + ctx.effort;"""
        ui.onNodeWithTag("pluginCode").performScrollTo().performTextReplacement(script)
        text("保存并运行").performScrollTo().performClick()
        ui.waitUntil(10_000) { model.pluginLogs.value.isNotEmpty() }
        assertEquals("check-m-high", model.pluginLogs.value.last().substringAfter("→ "))
        ui.onNodeWithText("→ check-m-high", substring = true).performScrollTo().assertIsDisplayed()
        val saved = SharedPreferencesPluginStore(ui.activity).load()
        assertEquals(script, saved.first().code)
        icon("返回对话").performClick()
        val sent = startTurn(selected = true)
        assertEquals("m", sent.getValue("model").jsonPrimitive.content)
        assertEquals("high", sent.getValue("effort").jsonPrimitive.content)
    }

    @Test
    fun streamAndScroll() {
        startTurn()
        val chat = ui.onNodeWithTag("conversation")
        val expected = (1..200).associate { "i$it" to "row-$it-end" }
        val started = SystemClock.elapsedRealtime()
        var deltas = 0
        for (batch in (1..expected.size).chunked(20)) {
            // Interleave multiple items; don't give the reducer a final snapshot
            // that could mask missing or duplicated deltas.
            for (part in 0..2) {
                for (index in batch) {
                    val delta = when (part) {
                        0 -> "row-"
                        1 -> index.toString()
                        else -> "-end"
                    }
                    server.send("""{"method":"item/agentMessage/delta","params":{
                        "threadId":"t","turnId":"r","itemId":"i$index","delta":"$delta"}}""")
                    deltas++
                }
            }
            awaitState { it.lastAgentText == "row-${batch.last()}-end" }
            chat.performScrollToIndex(0)
            text("row-${batch.last()}-end").assertIsDisplayed()
        }
        server.send("""{"method":"turn/completed","params":{"threadId":"t",
            "turn":{"id":"r","status":"completed","items":[]}}}""")
        awaitState { it.lastTurnStatus == "completed" }
        val elapsedMs = SystemClock.elapsedRealtime() - started
        val items = model.state.value.items.values
        val ids = items.map { it.id }
        val missing = (expected.keys - ids.toSet()).size
        val duplicates = ids.size - ids.toSet().size
        val invalid = items.count { !it.completed || it.turnId != "r" || it.text != expected[it.id] }
        Log.i("CodexUiD8", "rows=${items.size} deltas=$deltas elapsedMs=$elapsedMs " +
            "missing=$missing duplicates=$duplicates invalid=$invalid")
        assertEquals(expected.keys.toList(), ids)
        assertEquals(0, invalid)
        for (index in listOf(1, 100, 200)) {
            chat.performScrollToIndex(expected.size - index)
            text("row-$index-end").assertIsDisplayed()
            if (index == 100) {
                // Reverse layout anchors to the bottom, which can move when the IME closes.
                fun offset() = chat.fetchSemanticsNode().boundsInRoot.bottom -
                    text("row-100-end").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.bottom
                val before = offset()
                navigate("设置")
                text("显示与布局").assertIsDisplayed()
                icon("返回对话").performClick()
                assertEquals(before, offset(), 1f)
            }
        }
    }

    @Test
    fun resumeAfterRestartKeepsDraft() {
        startTurn()
        server.sendFixture("completed")
        awaitState { it.lastTurnStatus == "completed" }
        text("hello!").assertIsDisplayed()
        compose("still editing")
        server.restart()
        server.handshake()
        val resume = server.reply("thread/resume", """{"thread":{"id":"t"}}""")
        assertEquals("t", resume.getValue("threadId").jsonPrimitive.content)
        server.reply("thread/turns/list", """{"data":[{"id":"r","status":"completed",
            "items":[{"id":"i","type":"agentMessage","text":"recovered"}]}]}""")
        server.loadLists()
        awaitState { it.ready && it.lastAgentText == "recovered" && it.models.size == 2 }
        text("recovered").assertIsDisplayed()
        ui.onNodeWithTag("composer").assertTextContains("still editing")
        icon("发送").assertIsEnabled()
        server.assertIdle()
    }

    @Test
    fun steerAnswerDeclineAndInterrupt() {
        startTurn()
        compose("more")
        icon("插话").performClick()
        val params = server.reply("turn/steer", """{"turnId":"r"}""")
        assertEquals("r", params.getValue("expectedTurnId").jsonPrimitive.content)
        assertEquals("more", params.getValue("input").jsonArray.single().jsonObject["text"]?.jsonPrimitive?.content)
        awaitState { it.ready }
        server.sendFixture("questions")
        awaitState { it.requests.size == 1 }
        val questions = ui.assertInstantWindow(text("提交"), requireSecure = true)
        text("提交").assertIsNotEnabled()
        text("B\nSecond").performScrollTo().performClick()
        text("提交").assertIsNotEnabled()
        ui.onNodeWithTag("answer:notes").performScrollTo().performTextReplacement("custom")
        text("提交").assertIsEnabled().performClick()
        server.expectFixture("answered")
        awaitState { it.requests.isEmpty() }
        ui.assertWindowRemoved(questions)
        server.sendFixture("approval")
        awaitState { it.requests.size == 1 }
        text("pwd").assertIsDisplayed()
        text("拒绝").performClick()
        server.expectFixture("commandDeclined")
        awaitState { it.requests.isEmpty() && it.ready }
        // The IME can still be moving the composer after the dialog closes.
        // compactComposerKeepsInputAndTurnActionsReachable checks physical taps.
        icon("中断").assertIsDisplayed().assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        val interrupt = server.reply("turn/interrupt", "{}")
        assertEquals("t", interrupt.getValue("threadId").jsonPrimitive.content)
        assertEquals("r", interrupt.getValue("turnId").jsonPrimitive.content)
        server.send("""{"method":"turn/completed","params":{"threadId":"t",
            "turn":{"id":"r","status":"interrupted","items":[]}}}""")
        awaitState { it.ready && !it.busy }
        text("回合 1 · 已中断").assertIsDisplayed()
        icon("发送").assertIsNotEnabled()
        server.assertIdle()
    }

    @Test
    fun deletionRequiresCurrentSelectionAndRetainsOnlyFailedRows() {
        navigate("对话列表")
        icon("会话操作").performClick()
        text("刷新").performClick()
        server.reply("thread/list", """{"data":[{"id":"t"},{"id":"first"},{"id":"second"}]}""")
        awaitState { !it.loadingThreads && it.threads.size == 3 }
        icon("会话操作").performClick()
        text("全选").performClick()
        fun openDelete(): View {
            icon("会话操作").performClick()
            text("删除所选").performClick()
            text("删除").assertIsEnabled()
            return ui.assertInstantWindow(text("永久删除会话？"))
        }
        val confirmation = openDelete()
        server.sendFixture("archived")
        awaitState { it.checkedThreads == setOf("first", "second") }
        text("删除").assertIsNotEnabled()
        text("取消").performClick()
        text("永久删除会话？").assertDoesNotExist()
        ui.assertWindowRemoved(confirmation)
        server.assertIdle()

        openDelete()
        text("删除").performClick()
        val succeeded = server.reply("thread/delete", "{}")
        assertEquals("first", succeeded.getValue("threadId").jsonPrimitive.content)
        val failed = server.reject("thread/delete")
        assertEquals("second", failed.getValue("threadId").jsonPrimitive.content)
        // The failed row is no longer on page one, but must stay actionable.
        server.reply("thread/list", """{"data":[{"id":"new"}],"nextCursor":"p2"}""")
        awaitState { !it.loadingThreads && it.threadsCursor == "p2" }
        assertEquals(setOf("second"), model.state.value.checkedThreads)
        ui.onNodeWithTag("threadCheck:second").assertIsOn()
        ui.onNodeWithTag("threadFailure:second").assertIsDisplayed()
        text("删除失败：busy").assertIsDisplayed()

        openDelete()
        text("删除").performClick()
        val retry = server.reply("thread/delete", "{}")
        assertEquals("second", retry.getValue("threadId").jsonPrimitive.content)
        server.reply("thread/list", """{"data":[{"id":"new"}]}""")
        awaitState { !it.batchRunning && !it.loadingThreads && it.threadsCursor == null }
        assertEquals(emptySet<String>(), model.state.value.checkedThreads)
        assertEquals(emptyMap<String, String>(), model.state.value.threadFailures)
        server.assertIdle()
    }

    @Test
    fun historySupportsPerThreadConfigurationAndBatchArchive() {
        navigate("对话列表")
        icon("会话菜单").performClick()
        text("配置").performClick()
        val configuration = ui.assertInstantWindow(text("会话配置"))
        text("模型：base").assertIsDisplayed()
        text("模型：base").performClick()
        text("m").performClick()
        text("思考档位：low").assertIsDisplayed()
        text("思考档位：low").performClick()
        text("high").performClick()
        text("保存").performClick()
        awaitState { it.threadChoices["t"]?.model == "m" && it.threadChoices["t"]?.effort == "high" }
        ui.assertWindowRemoved(configuration)

        text("预览").performClick()
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        val preview = server.reply("thread/turns/list", """{"data":[]}""")
        assertEquals("3", preview.getValue("limit").jsonPrimitive.content)
        awaitState { it.ready }
        text("关闭").performClick()
        assertNull(model.state.value.threadId)
        assertEquals("base", model.state.value.model)

        text("Device history").performClick()
        server.reply("thread/resume", """{"thread":{"id":"t"},"model":"base"}""")
        server.reply("thread/turns/list", """{"data":[]}""")
        awaitState { it.ready && it.threadId == "t" }
        icon("发送").performClick()
        val sent = server.reply("turn/start", """{"turn":{"id":"r","status":"inProgress"}}""")
        assertEquals("m", sent.getValue("model").jsonPrimitive.content)
        assertEquals("high", sent.getValue("effort").jsonPrimitive.content)
        server.sendFixture("completed")
        awaitState { it.ready && it.lastTurnStatus == "completed" }
        navigate("对话列表")
        icon("会话操作").performClick()
        text("全选").performClick()
        icon("会话操作").performClick()
        text("归档所选").performClick()
        server.reply("thread/archive", "{}")
        server.reply("thread/list", """{"data":[]}""")
        awaitState { it.threads.isEmpty() && it.checkedThreads.isEmpty() }
        text("暂无历史会话").assertIsDisplayed()
        server.assertIdle()
    }
}
