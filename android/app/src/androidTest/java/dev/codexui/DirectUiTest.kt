package dev.codexui

import android.content.Context
import android.graphics.Bitmap
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.View
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.plugin.PluginDefinition
import dev.codexui.plugin.SharedPreferencesPluginStore
import dev.codexui.state.CodexViewModel
import dev.codexui.ui.AppContent
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.LocalCommitProbe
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.util.Collections

// A new MockWebServer can reuse an earlier test's port. Keep the real stores
// for the entire case (including reconnects), but never inherit another case's
// lastThread, model choices, display settings or saved scripts.
private class FreshPreviewPreferences : ExternalResource() {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val stores = listOf("codexui", "thread_choices", "display_scale", "codexui.plugins")
        .map { context.getSharedPreferences(it, Context.MODE_PRIVATE) }

    override fun before() {
        check(context.packageName in setOf("dev.codexui.preview", "dev.codexui.preview.layout",
            "dev.codexui.preview.settings", "dev.codexui.preview.chat", "dev.codexui.preview.perf"))
        check(stores.all { it.all.isEmpty() }) {
            "Use a fresh preview on a dedicated test device. Existing preferences were not modified."
        }
    }

    override fun after() {
        // ExternalResource only calls after() when before() succeeded. The
        // inner activity rule has already closed the activity and ViewModel.
        stores.forEach { check(it.edit().clear().commit()) }
    }
}

@RunWith(AndroidJUnit4::class)
class DirectUiTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(FreshPreviewPreferences()).around(ui)
    private val server = LoopbackServer()
    private lateinit var model: CodexViewModel

    private fun awaitState(predicate: (ConversationState) -> Boolean) {
        ui.waitUntil(15_000) { predicate(model.state.value) }
        ui.waitForIdle()
    }

    private fun icon(description: String) = ui.onNodeWithContentDescription(description)
    private fun text(value: String) = ui.onNodeWithText(value)
    private fun category(title: String) = text(title).performScrollTo().performClick()
    private fun back() {
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
    }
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
        drawer(label).assertIsEnabled().performClick()
    }

    @Test
    fun drawerRoundTripKeepsOutputOpenWhileReplyArrives() {
        startTurn()
        fun output(delta: String) = server.send("""{"method":"item/commandExecution/outputDelta","params":{
            "threadId":"t","turnId":"r","itemId":"cmd","delta":"$delta"}}""")
        output("before")
        awaitState { it.items.values.singleOrNull()?.output == "before" }
        ui.onNodeWithTag("activityStrip").performClick()
        text("查看输出").performClick()
        text("before").assertIsDisplayed()

        navigate("设置")
        text("显示与布局").performScrollTo().assertIsDisplayed()
        server.sendFixture("delta")
        output(" after")
        awaitState { it.lastAgentText == "hello" && it.items.values.first().output == "before after" }
        icon("返回对话").performClick()
        rendered("hello")
        text("收起输出").assertIsDisplayed()
        text("before after").assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun sideDrawerRoutesPagesAndBackPreservesDraftAndRequests() {
        compose("draft")
        val input = ui.onNodeWithTag("composer")
        input.performClick().assertIsFocused()
        icon("连接状态：已连接").assertIsDisplayed()
        openDrawer()
        ui.onNodeWithTag("drawerList").assertIsDisplayed()
        drawer("连接管理").assertIsDisplayed()
        // The focused editor can also expose a separate cursor-handle root.
        ui.onNode(isRoot() and hasAnyDescendant(hasTestTag("drawer")))
            .performTouchInput { click(Offset(width - 4f, center.y)) }
        drawer("连接管理").assertDoesNotExist()
        input.assertIsFocused().assertTextContains("draft")
        server.assertIdle()

        openDrawer()
        drawer("连接管理").assertIsDisplayed().performClick()
        text("断开连接").assertIsDisplayed()
        openDrawer()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        drawer("设置").assertDoesNotExist()
        text("断开连接").assertIsDisplayed()

        openDrawer()
        drawer("设置").performClick()
        text("显示与布局").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithTag("composer").assertTextContains("draft")

        compose("hello")
        startTurn()
        server.sendFixture("approval")
        awaitState { it.requests.size == 1 }
        // Only questions have a "later" button. Back dismisses this dialog
        // without submitting a decision and leaves the request inline.
        text("pwd").assertIsDisplayed()
        // Compose can be idle before Android has transferred input to the
        // dialog window. Send Back exactly once, then wait for focus to return.
        val activity = ui.activity
        ui.waitUntil(10_000) { ui.runOnUiThread { !activity.hasWindowFocus() } }
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitUntil(10_000) { ui.runOnUiThread { activity.hasWindowFocus() } }
        ui.waitForIdle()
        text("pwd").assertDoesNotExist()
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
        rendered("hello")
        text("命令审批 · 1 项待处理").assertIsDisplayed().performClick()
        text("pwd").assertIsDisplayed()
        assertEquals(1, model.state.value.requests.size)
        server.assertIdle()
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
        assertTrue(model.state.value.threadChoices.isEmpty())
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
    fun chatReadingSampleInBothThemes() {
        navigate("对话列表")
        text("Device history").performClick()
        server.reply("thread/resume", """{"thread":{"id":"t"},"model":"m","reasoningEffort":"high"}""")
        val lines = listOf(
            "从哪里开始？" to "先确认文件名。",
            "文件叫什么？" to "文件是 Main.kt。",
            "入口在哪？" to "入口是 main 函数。",
            "函数做什么？" to "它会打印一行问候。",
            "给个例子。" to "可以这样写：\\n\\n```kt\\nprintln(\\\"${"Hello, world! ".repeat(8)}\\\")\\n```",
            "检查通过了吗？" to "检查已通过。",
        )
        val turns = lines.mapIndexed { index, (question, answer) ->
            """{"id":"r$index","status":"completed","items":[
                {"type":"userMessage","id":"u","content":[{"type":"text","text":"$question"}]},
                {"type":"commandExecution","id":"cmd","command":"demo","status":"completed"},
                {"type":"agentMessage","id":"a","text":"$answer"}]}"""
        }
        server.reply("thread/turns/list", """{"data":[${turns.reversed().joinToString(",")}]}""")
        server.send("""{"method":"thread/tokenUsage/updated","params":{"threadId":"t","turnId":"r5",
            "tokenUsage":{"modelContextWindow":5000,"last":{"inputTokens":1250},"total":{"outputTokens":86}}}}""")
        awaitState { it.ready && it.turnCount == lines.size && it.usage?.lastInputTokens == 1250L }
        val dark = mutableStateOf(false)
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(dark.value)) {
                    CodexUiTheme {
                        Box(Modifier.fillMaxSize().testTag("readingSample")) {
                            DisplayLayout(DisplayScale()) { AppContent(model, openDisplay = {}) }
                        }
                    }
                }
            }
        }
        for (night in listOf(false, true)) {
            ui.runOnIdle { dark.value = night }
            rendered("可以这样写：")
            ui.onNodeWithTag("chatTitle").assertTextContains("Device history").assertIsDisplayed()
            ui.onNodeWithTag("chatDetails").assertTextContains("m · high · 上下文 25%").assertIsDisplayed()
            ui.onNodeWithTag("chatExecution").assertTextContains("已完成").assertIsDisplayed()
            // Two earlier short turns and the code example fit above the last pair.
            text("入口在哪？").assertIsDisplayed()
            text("函数做什么？").assertIsDisplayed()
            ui.onNodeWithTag("replyCode").assertIsDisplayed()
            val body = text("检查已通过。").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val question = text("检查通过了吗？").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val input = ui.onNodeWithTag("composer").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val image = ui.onNodeWithTag("readingSample").captureToImage().asAndroidBitmap()
            val mode = if (night) "dark" else "light"
            PlatformTestStorageRegistry.getInstance().openOutputFile("chat-$mode.png").use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            Log.i("CodexUiChat", "theme=$mode window=${image.width}x${image.height} " +
                "lastPairPx=${input.top - question.top} replyLinePx=${body.height}")
        }
        server.assertIdle()
    }

    @Test
    fun newThreadsRemainVisibleBeforeIndexing() {
        for (id in listOf("A", "B")) {
            navigate("新建对话")
            server.reply("thread/start", """{"thread":{"id":"$id","name":"Local $id","cwd":"/example"}}""")
            server.reply("thread/list", """{"data":[{"id":"t","name":"Device history"}]}""")
            awaitState { it.ready && !it.loadingThreads && it.threadId == id }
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
    fun sameFrameHistoryActionsPreserveEveryToggle() {
        var rowCommits = 0
        val probe: (String, android.view.View) -> Unit = { area, _ ->
            if (area == "historyRow") rowCommits++
        }
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CompositionLocalProvider(LocalCommitProbe provides probe) {
                    CodexUiTheme { DisplayLayout(DisplayScale()) { AppContent(model, openDisplay = {}) } }
                }
            }
        }
        navigate("对话列表")
        icon("会话操作").performClick()
        text("刷新").performClick()
        server.reply("thread/list", """{"data":[{"id":"A"},{"id":"B"},{"id":"C"}]}""")
        awaitState { !it.loadingThreads && it.threads.size == 3 }
        ui.onNodeWithTag("threadTitle:A").performTouchInput { longClick() }
        ui.onNodeWithTag("threadCheck:A").assertIsOn()
        fun clickAction(tag: String) =
            requireNotNull(ui.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        // Dispatch both callbacks from the same composition without letting
        // an intervening idle wait hide a stale replacement of the selection.
        val titleB = clickAction("threadTitle:B")
        val checkC = clickAction("threadCheck:C")
        ui.runOnIdle {
            rowCommits = 0
            assertTrue(titleB())
            assertTrue(checkC())
            assertEquals(setOf("A", "B", "C"), model.state.value.checkedThreads)
        }
        for (id in listOf("A", "B", "C")) ui.onNodeWithTag("threadCheck:$id").assertIsOn()
        ui.runOnIdle { assertEquals(2, rowCommits) }
        val checkB = clickAction("threadCheck:B")
        ui.runOnIdle {
            assertTrue(checkB())
            assertEquals(setOf("A", "C"), model.state.value.checkedThreads)
            assertTrue(checkB())
            assertEquals(setOf("A", "B", "C"), model.state.value.checkedThreads)
        }
        back()
        ui.onNodeWithTag("threadCheck:A").assertDoesNotExist()
        ui.onNodeWithTag("threadTitle:A").assertIsDisplayed()
        assertNull(model.state.value.threadId)
        server.assertIdle()
    }

    @Test
    fun crossSectionSelectionStaysPutDuringChatDeltas() {
        navigate("新建对话")
        server.reply("thread/start", """{"thread":{"id":"fresh","name":"Pending"}}""")
        val rows = (1..99).joinToString(",") { """{"id":"row-$it"}""" }
        server.reply("thread/list", """{"data":[{"id":"t","name":"Indexed"},$rows],"nextCursor":"more"}""")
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

        // An overlapping page promotes the pending row while replies continue.
        // Verify the last visible title stays put, not just that it still exists.
        val list = ui.onNodeWithTag("threadList")
        list.performScrollToKey("more")
        val anchor = ui.onNodeWithTag("threadTitle:row-99")
        val top = anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        text("加载更多会话").performClick()
        repeat(30) {
            server.send("""{"method":"item/agentMessage/delta","params":{
                "threadId":"fresh","turnId":"r","itemId":"reply","delta":"y"}}""")
        }
        server.reply("thread/list", """{"data":[{"id":"row-99","name":"Updated"},
            {"id":"fresh","name":"Promoted"},{"id":"fresh"},{"id":"next"}]}""")
        val reply = "x".repeat(30) + "y".repeat(30)
        awaitState { it.lastAgentText == reply && !it.loadingThreads && it.threadsCursor == null }
        assertEquals(102, model.state.value.threads.size)
        assertTrue(model.state.value.newThreads.isEmpty())
        assertEquals(top, anchor.assertTextContains("Updated").fetchSemanticsNode().boundsInRoot.top, 1f)
        list.performScrollToKey("thread:fresh")
        pending.assertTextContains("Promoted")
        ui.onNodeWithTag("threadCheck:fresh").assertIsOn()
        list.performScrollToIndex(0)
        ui.onNodeWithTag("threadCheck:t").assertIsOn()
        assertEquals(setOf("fresh", "t"), model.state.value.checkedThreads)
        icon("退出多选").performClick()
        icon("返回对话").performClick()
        text(reply).assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun streamingActivityAttachesBelowReplyAndCollapsesWithoutLosingOutput() {
        startTurn()
        server.send("""{"method":"item/reasoning/summaryTextDelta","params":{
            "threadId":"t","turnId":"r","itemId":"a","delta":"Short summary"}}""")
        awaitState { it.items.size == 1 }
        val strip = ui.onNodeWithTag("activityStrip")
        strip.assertIsDisplayed()
        icon("复制原文").assertDoesNotExist()
        text("Short summary").assertDoesNotExist()
        server.send("""{"method":"item/completed","params":{"threadId":"t","turnId":"r",
            "item":{"id":"cmd","type":"commandExecution","command":"echo demo",
            "aggregatedOutput":"result line","status":"failed"}}}""")
        server.sendFixture("fileStarted")
        server.sendFixture("completed")
        awaitState { it.lastTurnStatus == "completed" && it.items.size == 4 }
        strip.assertTextContains("推理 · 命令 · 文件变更 · 1 项失败").assertIsDisplayed()
        text("echo demo").assertDoesNotExist()
        val reply = text("hello!").fetchSemanticsNode().boundsInRoot
        assertTrue(strip.fetchSemanticsNode().boundsInRoot.top >= reply.bottom)
        strip.performClick()
        text("Short summary").assertIsDisplayed()
        text("命令 · 失败").assertIsDisplayed()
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
        val strip = ui.onNodeWithTag("activityStrip")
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
        strip.assertTextContains("命令 · 回合已中断").assertIsDisplayed()
        text("first second").assertDoesNotExist()
        strip.performClick()
        text("first second").assertIsDisplayed()
        server.assertIdle()
    }

    @Test
    fun expandedOutputSurvivesNavigationButStaysLocalToTheActiveChat() {
        fun history(status: String, output: String) = """{"data":[{"id":"r","status":"$status","items":[
            {"type":"commandExecution","id":"cmd","command":"demo","aggregatedOutput":"$output"}]}]}"""
        val strip = ui.onNodeWithTag("activityStrip")
        fun assertExpansion(expected: String) {
            assertEquals(expected, strip.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        }

        navigate("对话列表")
        text("Device history").performClick()
        server.reply("thread/resume", """{"thread":{"id":"t"},"model":"m","reasoningEffort":"high"}""")
        server.reply("thread/turns/list", history("inProgress", "first"))
        awaitState { it.ready && it.turnId == "r" }
        strip.performClick()
        text("查看输出").performClick()
        text("first").assertIsDisplayed()
        navigate("设置")
        server.send("""{"method":"item/commandExecution/outputDelta","params":{
            "threadId":"t","turnId":"r","itemId":"cmd","delta":" second"}}""")
        server.sendFixture("delta")
        server.sendFixture("completed")
        server.send("""{"method":"thread/tokenUsage/updated","params":{"threadId":"t","turnId":"r",
            "tokenUsage":{"modelContextWindow":5000,"last":{"inputTokens":1250}}}}""")
        awaitState { !it.busy && it.usage?.lastInputTokens == 1250L }
        back()
        rendered("hello!")
        assertExpansion("已展开")
        text("first second").assertIsDisplayed()
        ui.onNodeWithTag("chatDetails").assertTextContains("m · high · 上下文 25%")

        // The same thread in a read-only dialog is a different reading surface.
        navigate("对话列表")
        text("预览").performClick()
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", history("completed", "preview"))
        awaitState { it.ready }
        assertExpansion("已收起")
        strip.performClick()
        text("查看输出").assertIsDisplayed()
        text("preview").assertDoesNotExist()
        text("关闭").performClick()
        icon("返回对话").performClick()
        assertExpansion("已展开")
        text("first second").assertIsDisplayed()

        // Reuse both IDs in a different thread. Neither toggle may carry over.
        navigate("对话列表")
        icon("会话操作").performClick()
        text("刷新").performClick()
        server.reply("thread/list", """{"data":[{"id":"other","name":"Second"}]}""")
        awaitState { !it.loadingThreads && it.threads.singleOrNull()?.id == "other" }
        text("Second").performClick()
        server.reply("thread/resume", """{"thread":{"id":"other"},"model":"base"}""")
        server.reply("thread/turns/list", history("interrupted", "different"))
        awaitState { it.ready && it.threadId == "other" }
        ui.onNodeWithTag("chatTitle").assertTextContains("Second")
        ui.onNodeWithTag("chatDetails").assertTextContains("base · — · 上下文 —")
        ui.onNodeWithTag("chatExecution").assertTextContains("已中断")
        assertExpansion("已收起")
        strip.performClick()
        text("different").assertDoesNotExist()
        text("查看输出").performClick()
        text("different").assertIsDisplayed()
        text("first second").assertDoesNotExist()
        server.assertIdle()
    }

    @Test
    fun toolFailuresMatchInPreviewResumeAndLiveCorrections() {
        fun command(id: String, status: String) =
            """{"id":"$id","type":"commandExecution","command":"run $id","status":"$status"}"""
        val history = """{"data":[{"id":"r","status":"inProgress","items":[
            ${command("a", "failed")},${command("b", "completed")},${command("c", "inProgress")}]}]}"""
        val strip = ui.onNodeWithTag("activityStrip")
        fun checkMixed() {
            strip.assertTextContains("命令 ×3 · 1 项失败 · 进行中")
            strip.performClick()
            text("命令 · 失败").assertIsDisplayed()
            text("命令 · 已完成").assertIsDisplayed()
            text("命令 · 进行中").assertIsDisplayed()
            strip.performClick()
        }
        navigate("对话列表")
        text("预览").performClick()
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", history)
        rendered("命令 ×3 · 1 项失败 · 进行中")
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
        rendered("命令 ×3 · 2 项失败 · 进行中")
        complete("a", "completed")
        rendered("命令 ×3 · 1 项失败 · 进行中")
        complete("b", "completed")
        rendered("命令 ×3 · 进行中")
        complete("c", "completed")
        rendered("命令 ×3")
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
        ui.onNodeWithTag("activityStrip").assertTextContains("命令 · 回合失败").assertIsDisplayed()
        text("demo").assertDoesNotExist()
        icon("复制输出").assertDoesNotExist()
        ui.onNodeWithTag("activityStrip").performClick()
        icon("复制输出").assertIsDisplayed()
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
        ui.onNodeWithTag("activityStrip").assertTextContains("命令 · 回合失败").assertIsDisplayed()
        text("demo").assertDoesNotExist()
        ui.onNodeWithTag("activityStrip").performClick()
        text("命令 · 已完成").assertIsDisplayed()
        text("ok").assertDoesNotExist()
        ui.onNodeWithTag("activityStrip").performClick()
        text("加载更早回合").performScrollTo().performClick()
        server.reply("thread/turns/list", """{"data":[{"id":"older","status":"completed","items":[
            {"id":"reply","type":"agentMessage","text":"# Older reply"}]}]}""")
        awaitState { it.historyCursor == null && it.items.size == 3 }
        ui.onNodeWithTag("conversation").performScrollToKey(dev.codexui.domain.StreamItem.keyFor("older", "reply"))
        rendered("Older reply")
        ui.onNodeWithTag("composer").assertTextContains("hello")
        server.assertIdle()
    }

    @Test
    fun narrowChatKeepsTitleActionsAndWrappedMessagesAboveTheComposer() {
        val question = "请检查这里的长消息能否正常换行。".repeat(2)
        navigate("对话列表")
        text("Device history").performClick()
        server.reply("thread/resume", """{"thread":{"id":"t"}}""")
        server.reply("thread/turns/list", """{"data":[{"id":"r","status":"interrupted","items":[
            {"type":"userMessage","id":"u","content":[{"type":"text","text":"$question"}]},
            {"type":"agentMessage","id":"a","text":"正文可选取。"}]}]}""")
        awaitState { it.ready && it.threadId == "t" && it.items.size == 2 }
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    Box {
                        Box(Modifier.width(280.dp)) {
                            val system = Density(LocalDensity.current.density, fontScale = 1.6f)
                            CompositionLocalProvider(LocalDensity provides system) {
                                DisplayLayout(DisplayScale()) { AppContent(model, openDisplay = {}) }
                            }
                        }
                    }
                }
            }
        }
        compose("保留草稿")
        val title = ui.onNodeWithTag("chatTitle").assertTextContains("Device history")
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val status = ui.onNodeWithTag("chatExecution").assertTextContains("已中断")
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val target = ui.activity.resources.displayMetrics.density * 48f
        val bounds = icon("打开菜单").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.right <= title.left && bounds.width >= target - 1 && bounds.height >= target - 1)
        val user = icon("你").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val reply = text("正文可选取。").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val copy = icon("复制原文").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val field = ui.onNodeWithTag("composer").assertTextContains("保留草稿").fetchSemanticsNode().boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        text(question).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().let { it.lineCount > 1 && !it.hasVisualOverflow })
        assertTrue(user.left > reply.left && user.top >= status.bottom && user.bottom <= reply.top)
        assertTrue(reply.bottom <= copy.top && copy.bottom <= field.top)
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
        val store = ui.activity.getSharedPreferences("display_scale", Context.MODE_PRIVATE)
        fun open() {
            navigate("设置")
            category("显示与布局")
        }
        fun setScale(tag: String, value: Float) {
            ui.onNodeWithTag(tag).performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(value) }
        }
        open()
        setScale("globalScale", 90f)
        setScale("localScale", 120f)
        text("局部比例 · 120%").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("saveScale").performClick()
        assertEquals(90, store.getInt("controls", -1))
        assertEquals(120, store.getInt("REPLY", -1))
        category("显示与布局")
        text("全部还原").performClick()
        text("取消").performClick()
        category("显示与布局")
        text("全局比例 · 90%").performScrollTo().assertIsDisplayed()
        text("全部还原").performClick()
        ui.onNodeWithTag("saveScale").performClick()
        assertEquals(100, store.getInt("controls", -1))
        assertTrue(!store.contains("REPLY"))
        icon("返回对话").performClick()
        ui.onNodeWithTag("composer").assertTextContains("hello")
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
            model.runPlugin(PluginDefinition("mock-start", "test", code = "return await api.newThread({});"))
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
    fun pluginShortcutsAreOptInAndNeverRunOnNavigation() {
        val script = PluginDefinition("test-link", "示例入口", enabled = true, code = "return 42;")
        ui.runOnIdle { model.savePlugin(script) }
        navigate("插件")
        text("示例入口 · manual").performScrollTo().performClick()
        for (slot in listOf("drawer", "settings")) {
            ui.onNodeWithTag("shortcut:$slot").performScrollTo().assertIsOff().performClick().assertIsOn()
        }
        text("保存").performScrollTo().performClick()
        val saved = SharedPreferencesPluginStore(ui.activity).load().single { it.id == script.id }
        assertEquals(setOf("drawer", "settings"), saved.shortcuts)
        val links = model.plugins.value.drawerLinks
        back()
        openDrawer()
        ui.onNodeWithTag("drawerPlugin:test-link").assertIsDisplayed().performClick()
        val editor = ui.onNodeWithTag("pluginCode")
        editor.performScrollTo().assertTextContains(script.code).performTextReplacement("return 99;")
        navigate("设置")
        text("继续编辑").performClick()
        editor.assertTextContains("return 99;")
        navigate("设置")
        text("丢弃修改").performClick()
        ui.onNodeWithTag("settingsPlugin:test-link").performScrollTo().performClick()
        editor.performScrollTo().assertTextContains(script.code)
        icon("返回设置").performClick()
        assertSame(links, model.plugins.value.drawerLinks)
        ui.runOnIdle { model.savePlugin(saved.copy(name = "新名称", shortcuts = setOf("settings"))) }
        ui.onNodeWithTag("settingsPlugin:test-link").performScrollTo().assertTextContains("新名称")
        openDrawer()
        ui.onNodeWithTag("drawerPlugin:test-link").assertDoesNotExist()
        back()
        ui.runOnIdle { model.savePlugin(saved.copy(enabled = false)) }
        ui.onNodeWithTag("settingsPlugin:test-link").assertDoesNotExist()
        openDrawer()
        ui.onNodeWithTag("drawerPlugin:test-link").assertDoesNotExist()
        ui.runOnIdle { model.savePlugin(saved.copy(shortcuts = setOf("drawer"))) }
        ui.onNodeWithTag("drawerPlugin:test-link").assertIsDisplayed()
        ui.runOnIdle { model.deletePlugin(script.id) }
        ui.onNodeWithTag("drawerPlugin:test-link").assertDoesNotExist()
        back()
        ui.onNodeWithTag("settingsPlugin:test-link").assertDoesNotExist()
        assertTrue(SharedPreferencesPluginStore(ui.activity).load().none { it.id == script.id })
        assertTrue(model.pluginLogs.value.isEmpty())
        assertTrue(model.runningPlugins.value.isEmpty())
        server.assertIdle()
    }

    @Test
    fun selectModelSaveAndRunPlugin() {
        navigate("设置")
        text("模型：base").performClick()
        text("m").performClick()
        text("推理强度：low").performClick()
        text("high").performClick()
        text("推理强度：high").assertIsDisplayed()
        ui.onNodeWithTag("pluginCode").assertDoesNotExist()
        category("脚本与插件")
        val script = """return "check-" + ctx.model + "-" + ctx.effort;"""
        ui.onNodeWithTag("pluginCode").performScrollTo().performTextReplacement(script)
        text("保存并运行").performScrollTo().performClick()
        ui.waitUntil(10_000) { model.pluginLogs.value.isNotEmpty() }
        assertEquals("check-m-high", model.pluginLogs.value.last().substringAfter("→ "))
        ui.onNodeWithText("→ check-m-high", substring = true).performScrollTo().assertIsDisplayed()
        val saved = SharedPreferencesPluginStore(ui.activity).load()
        assertEquals(script, saved.first().code)
        icon("返回设置").performClick()
        ui.onNodeWithTag("pluginCode").assertDoesNotExist()
        assertTrue(model.runningPlugins.value.isEmpty())
        icon("返回对话").performClick()
        val sent = startTurn(selected = true)
        assertEquals("m", sent.getValue("model").jsonPrimitive.content)
        assertEquals("high", sent.getValue("effort").jsonPrimitive.content)
    }

    @Test
    fun settingsRechecksSavedChoiceOnSameEndpointBeforeShowingIt() {
        navigate("新建对话")
        server.reply("thread/start", """{"thread":{"id":"t","cwd":"/example"},"model":"base"}""")
        server.reply("thread/list", """{"data":[{"id":"t"}]}""")
        awaitState { it.ready && it.threadId == "t" && !it.loadingThreads }
        navigate("设置")
        text("模型：base").performClick()
        text("m").performClick()
        text("推理强度：low").performClick()
        text("high").performClick()
        text("推理强度：high").assertIsDisplayed()

        server.restart()
        server.handshake()
        awaitState { it.connection == ConnectionStatus.RESTORING }
        text("模型：恢复会话中").assertIsNotEnabled()
        text("会话 ID：—").assertIsDisplayed()
        val resume = server.reply("thread/resume", """{"thread":{"id":"t"},"model":"base"}""")
        assertEquals("t", resume.getValue("threadId").jsonPrimitive.content)
        server.reply("thread/turns/list", """{"data":[]}""")
        awaitState { it.threadId == "t" && it.loadingModels && it.pendingChoice }
        text("模型：正在加载模型").assertIsNotEnabled()
        text("推理强度：正在加载模型").assertIsNotEnabled()
        text("推理强度：high").assertDoesNotExist()
        server.loadLists()
        awaitState { it.ready && !it.loadingModels && !it.pendingChoice }
        text("会话 ID：t").assertIsDisplayed()
        text("模型：m").assertIsEnabled()
        text("推理强度：high").assertIsEnabled()
        server.assertIdle()
    }

    @Test
    fun settingsKeepsDraftLiveUsageAndApprovalsAcrossPages() {
        startTurn()
        compose("unsent draft")
        server.send("""{"method":"thread/tokenUsage/updated","params":{"threadId":"t","turnId":"r",
            "tokenUsage":{"modelContextWindow":5000,"total":{"totalTokens":420,"outputTokens":36},
            "last":{"inputTokens":120,"cachedInputTokens":12}}}}""")
        awaitState { it.usage?.totalTokens == 420L }
        text("base · — · 上下文 2%").assertIsDisplayed()
        text("进行中").assertIsDisplayed()
        text("累计 Token：420").assertDoesNotExist()
        navigate("设置")
        text("模型：base").assertIsDisplayed()
        text("推理强度：无可选档位").assertIsDisplayed().assertIsNotEnabled()
        text("上下文：120 / 5000").assertIsDisplayed()
        text("剩余上下文：4880").assertIsDisplayed()
        text("累计 Token：420").assertIsDisplayed()
        text("输出：36 · 最近缓存：12").assertIsDisplayed()
        text("会话 ID：t").assertIsDisplayed()
        icon("复制工作目录").assertIsDisplayed()
        text("详细信息").performClick()
        text("累计 Token：420").assertDoesNotExist()
        text("详细信息").performClick()
        text("断开连接").assertDoesNotExist()
        category("审批与权限")
        text("沙箱范围：待核对").assertIsDisplayed()
        back()
        icon("返回对话").assertIsDisplayed()
        text("沙箱范围：待核对").assertDoesNotExist()
        category("连接管理")
        text("断开连接").assertIsDisplayed()
        server.sendFixture("delta")
        server.sendFixture("approval")
        awaitState { it.requests.size == 1 && it.lastAgentText == "hello" }
        text("pwd").assertIsDisplayed()
        text("拒绝").performClick()
        server.expectFixture("commandDeclined")
        awaitState { it.requests.isEmpty() }
        icon("返回设置").performClick()
        text("详细信息").assertIsDisplayed()
        back()
        ui.onNodeWithTag("composer").assertTextContains("unsent draft")
        text("hello").assertIsDisplayed()
        assertTrue(model.pluginLogs.value.isEmpty())
        server.assertIdle()
    }

    @Test
    fun scriptDraftRequiresConfirmationOnSwitchAndBothBackActions() {
        val before = model.plugins.value
        navigate("设置")
        category("脚本与插件")
        val editor = ui.onNodeWithTag("pluginCode")
        val script = "return 12345;"
        // The confirmation lives in a separate window. Observe each open
        // and close before looking up a button in the next window.
        fun confirm(action: String) {
            rendered("脚本尚未保存")
            rendered(action)
            text(action).performClick()
            ui.waitUntil(10_000) { ui.onAllNodes(hasText("脚本尚未保存")).fetchSemanticsNodes().isEmpty() }
        }
        editor.performScrollTo().performTextReplacement(script)
        back()
        confirm("继续编辑")
        editor.assertTextContains(script)
        text("新建").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        confirm("继续编辑")
        editor.assertTextContains(script)
        icon("返回设置").performClick()
        confirm("丢弃修改")
        editor.assertDoesNotExist()
        // Re-entering the editor creates a new draft guard. Back must consult
        // this visit's draft, not the clean guard from the previous visit.
        category("脚本与插件")
        editor.performScrollTo().assertTextContains(before.first().code)
        editor.performTextReplacement("return 67890;")
        back()
        confirm("丢弃修改")
        editor.assertDoesNotExist()
        icon("返回对话").assertIsDisplayed()
        assertEquals(before, model.plugins.value)
        assertTrue(model.pluginLogs.value.isEmpty())
        assertTrue(model.runningPlugins.value.isEmpty())
        back()
        ui.onNodeWithTag("composer").assertTextContains("hello")
        server.assertIdle()
    }

    @Test
    fun settingsKeepsChatScrollAndTracksOnlyActivePluginJobs() {
        startTurn()
        for (n in 1..20) {
            server.send("""{"method":"item/completed","params":{"threadId":"t","turnId":"r",
                "item":{"id":"i$n","type":"agentMessage","text":"reply-$n"}}}""")
        }
        awaitState { it.items.size == 20 }
        val chat = ui.onNodeWithTag("conversation")
        chat.performScrollToIndex(10)
        // The keyboard closes in settings, resizing the window. The reversed
        // chat anchors rows to the viewport bottom, not the screen origin.
        fun anchoredBounds() = text("reply-10").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            .translate(Offset(0f, -chat.fetchSemanticsNode().boundsInRoot.bottom))
        val before = anchoredBounds()
        navigate("设置")
        val enabled = model.plugins.value.count { it.enabled }
        text("已启用 $enabled · 空闲").performScrollTo().assertIsDisplayed()
        val script = PluginDefinition("mock-wait", "mock", code = "await api.sleep(30000);")
        ui.runOnIdle { model.runPlugin(script) }
        text("已启用 $enabled · 运行中 1").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { model.stopPlugin(script.id) }
        text("已启用 $enabled · 空闲").performScrollTo().assertIsDisplayed()
        back()
        ui.onNodeWithTag("composer").assertIsDisplayed()
        assertEquals(before, anchoredBounds())
        server.assertIdle()
    }

    @Test
    fun rawReplyPreferenceChangesOnlyPresentation() {
        startTurn()
        server.send("""{"method":"item/agentMessage/delta","params":{
            "threadId":"t","turnId":"r","itemId":"i","delta":"**原文**"}}""")
        awaitState { it.lastAgentText == "**原文**" }
        rendered("原文")
        ui.onNodeWithTag("activityStrip").assertDoesNotExist()
        assertTrue(icon("复制原文").fetchSemanticsNode().boundsInRoot.top >=
            text("原文").fetchSemanticsNode().boundsInRoot.bottom)
        navigate("设置")
        category("显示与布局")
        ui.onNodeWithTag("markdownToggle").assertIsOn().performClick().assertIsOff()
        ui.onNodeWithTag("saveScale").performClick()
        icon("返回对话").performClick()
        text("**原文**").assertIsDisplayed()
        icon("复制原文").assertIsEnabled()
        navigate("设置")
        category("显示与布局")
        ui.onNodeWithTag("markdownToggle").assertIsOff().performClick()
        ui.onNodeWithTag("saveScale").performClick()
        back()
        ui.onNodeWithTag("composer").assertIsDisplayed()
        rendered("原文")
        assertEquals("**原文**", model.state.value.items.values.single().text)
        assertEquals("**原文**", model.state.value.lastAgentText)
        server.assertIdle()
    }

    @Test
    fun streamAcrossSurfaces() {
        startTurn()
        val counts = mutableMapOf<String, Int>()
        var previewView: View? = null
        val probe: (String, android.view.View) -> Unit = { area, view ->
            counts[area] = counts.getOrDefault(area, 0) + 1
            if (area == "preview") previewView = view
        }
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CompositionLocalProvider(LocalCommitProbe provides probe) {
                    CodexUiTheme {
                        Box(Modifier.height(480.dp)) {
                            DisplayLayout(DisplayScale()) { AppContent(model, openDisplay = {}) }
                        }
                    }
                }
            }
        }
        fun append(n: Int, part: String) = server.send("""{"method":"item/agentMessage/delta",
            "params":{"threadId":"t","turnId":"r","itemId":"i$n","delta":"$part"}}""")
        for (n in 1..200) append(n, "row-$n")
        awaitState { it.items.size == 200 }
        val results = mutableListOf<String>()
        var suffix = ""
        fun sample(area: String, tag: String, reverse: Boolean) {
            val node = ui.onNodeWithTag(tag)
            check(ui.runOnIdle { counts.getOrDefault(area, 0) > 0 })
            val owner = if (area == "preview") ui.runOnIdle { requireNotNull(previewView) } else null
            val window = if (owner == null) ui.activity.window else
                ui.runOnIdle { (owner.parent as DialogWindowProvider).window }
            val swipePreview = owner?.let { previewSwipe(it, tag) }
            if (swipePreview == null) node.assertIsDisplayed()
            for (round in 0..3) for (deltas in listOf(0, 600)) {
                val frames = mutableListOf<Long>()
                var dropped = 0
                val listener = Window.OnFrameMetricsAvailableListener { _, frame, lost ->
                    dropped += lost
                    val ns = frame.getMetric(FrameMetrics.TOTAL_DURATION)
                    if (ns > 0 && frame.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) frames += ns
                }
                val before = Debug.getRuntimeStats()
                ui.runOnIdle {
                    counts.clear()
                    window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
                }
                try {
                    // Longer samples on short pages, still exactly 600 updates.
                    val batches = if (area == "settings" || area == "preview") 24 else 6
                    for (batch in 0 until batches) {
                        if (deltas != 0) {
                            val size = deltas / batches
                            val start = batch * size % 200
                            for (n in start + 1..start + size) append(n, ".")
                            val expected = "row-${start + size}$suffix."
                            awaitState { it.lastAgentText == expected }
                            if (start + size == 200) suffix += "."
                        }
                        val down = (batch % 2 == 0) == reverse
                        if (swipePreview != null) swipePreview(down) else node.performTouchInput {
                            if (down) swipeDown(startY = bottom * .2f, endY = bottom * .8f)
                            else swipeUp(startY = bottom * .8f, endY = bottom * .2f)
                        }
                    }
                    ui.waitUntil(5_000) { ui.runOnUiThread { frames.size >= 3 } }
                } finally {
                    ui.runOnIdle { window.removeOnFrameMetricsAvailableListener(listener) }
                }
                val after = Debug.getRuntimeStats()
                fun change(key: String) = after.getValue(key).toLong() - before.getValue(key).toLong()
                val sorted = ui.runOnIdle { frames.sorted() }
                fun p(q: Int) = sorted[(sorted.size * q - 1) / 100] / 1000
                val commits = ui.runOnIdle { counts.toMap() }
                assertEquals("Closed drawer must not recompose during streaming", 0, commits["drawer"] ?: 0)
                val live = model.state.value.items.values
                assertEquals((1..200).map { "row-$it$suffix" }, live.map { it.text })
                results += "surface=$area round=$round deltas=$deltas root=${commits["root"] ?: 0} " +
                    "commits=${commits[area] ?: 0} frames=${sorted.size} p95Us=${p(95)} p99Us=${p(99)} " +
                    "over100ms=${sorted.count { it > 100_000_000L }} droppedReports=$dropped " +
                    "allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")}"
            }
        }
        sample("top", "conversation", true)
        navigate("对话列表")
        icon("会话操作").performClick()
        text("刷新").performClick()
        val rows = (1..200).joinToString(",") {
            val id = if (it == 1) "t" else "row-$it"
            """{"id":"$id","name":"Thread $it"}"""
        }
        server.reply("thread/list", """{"data":[$rows]}""")
        awaitState { !it.loadingThreads && it.threads.size == 200 }
        sample("history", "threadList", false)
        ui.onNodeWithTag("threadList").performScrollToIndex(0)
        ui.onAllNodesWithText("预览")[0].performClick()
        server.reply("thread/read", """{"thread":{"id":"t"}}""")
        val replies = (1..200).joinToString(",") { """{"type":"agentMessage","id":"p$it","text":"Preview $it"}""" }
        server.reply("thread/turns/list", """{"data":[{"id":"p","status":"completed","items":[$replies]}]}""")
        awaitState { it.ready }
        sample("preview", "conversation", true)
        text("关闭").performClick()
        icon("返回对话").performClick()
        navigate("设置")
        sample("settings", "settingsHome", false)
        category("连接管理")
        back()
        back()
        ui.onNodeWithTag("conversation").performScrollToIndex(0)
        rendered("row-200$suffix")
        server.assertIdle()
        PlatformTestStorageRegistry.getInstance().openOutputFile("surfaces.txt").bufferedWriter().use {
            for (line in results) it.appendLine(line)
        }
    }

    // The preview has its own Compose owner and a fixed viewport. Resolve
    // it once: performTouchInput's diagnostic tree walk on each swipe can
    // race the dialog's layout on the instrumentation thread.
    private fun previewSwipe(owner: View, tag: String): (Boolean) -> Unit {
        val node = ui.onAllNodesWithTag(tag).fetchSemanticsNodes().single()
        val bounds = ui.runOnIdle { node.boundsInRoot }
        val scroll = ui.runOnIdle { node.config[SemanticsProperties.VerticalScrollAxisRange] }
        check(bounds.width > 0 && bounds.height > 0)
        var first = true
        return { down ->
            val before = ui.runOnIdle { scroll.value() }
            val start = SystemClock.uptimeMillis()
            for (step in 0..6) ui.runOnIdle {
                val action = when (step) {
                    0 -> MotionEvent.ACTION_DOWN
                    6 -> MotionEvent.ACTION_UP
                    else -> MotionEvent.ACTION_MOVE
                }
                val offset = step.coerceAtMost(5) * .12f
                val y = bounds.top + bounds.height * (if (down) .2f + offset else .8f - offset)
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, bounds.center.x, y, 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    check(owner.dispatchTouchEvent(event))
                } finally {
                    event.recycle()
                }
            }
            if (first) {
                check(ui.runOnIdle { scroll.value() != before }) { "Preview did not scroll" }
                first = false
            }
        }
    }

    @Test
    fun scriptComputationKeepsInputAndStopAvailable() {
        val script = PluginDefinition("mock-busy", "mock-busy", code = """
            for (var i = 0; i < 20; i += 1) {
                var sum = 0;
                for (var j = 0; j < 1000; j += 1) { sum += j; }
                await api.sleep(250);
            }
            api.log("unexpected completion");
        """.trimIndent())
        ui.runOnIdle { model.runPlugin(script) }
        compose("draft during computation")
        ui.onNodeWithTag("composer").assertTextContains("draft during computation")
        navigate("设置")
        text("脚本与插件").performScrollTo().assertIsDisplayed()
        assertTrue(script.id in model.runningPlugins.value)
        ui.runOnIdle { model.stopPlugin(script.id) }
        back()
        ui.onNodeWithTag("composer").assertTextContains("draft during computation")
        assertTrue(model.runningPlugins.value.isEmpty())
        assertTrue(model.pluginLogs.value.none { "unexpected completion" in it })
        server.assertIdle()
    }

    @Test
    fun streamAndScroll() {
        startTurn()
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
            ui.onNodeWithTag("conversation").performScrollToIndex(0)
            // Reducer completion can precede the throttled Markdown render.
            rendered("row-${batch.last()}-end")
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
            ui.onNodeWithTag("conversation").performScrollToIndex(expected.size - index)
            text("row-$index-end").assertIsDisplayed()
        }
    }

    @Test
    fun resumeAfterRestartKeepsDraft() {
        startTurn()
        server.sendFixture("completed")
        server.send("""{"method":"thread/tokenUsage/updated","params":{"threadId":"t","turnId":"r",
            "tokenUsage":{"modelContextWindow":5000,"last":{"inputTokens":1250}}}}""")
        awaitState { it.lastTurnStatus == "completed" && it.usage?.lastInputTokens == 1250L }
        text("hello!").assertIsDisplayed()
        val details = ui.onNodeWithTag("chatDetails")
        details.assertTextContains("base · — · 上下文 25%")
        compose("still editing")
        server.restart()
        server.handshake()
        awaitState { it.connection == ConnectionStatus.RESTORING }
        ui.onNodeWithTag("chatTitle").assertTextContains("新对话")
        ui.onNodeWithTag("chatExecution").assertTextContains("—")
        details.assertTextContains("— · — · 上下文 —")
        val resume = server.reply("thread/resume", """{"thread":{"id":"t"}}""")
        assertEquals("t", resume.getValue("threadId").jsonPrimitive.content)
        server.reply("thread/turns/list", """{"data":[{"id":"r","status":"completed",
            "items":[{"id":"i","type":"agentMessage","text":"recovered"}]}]}""")
        awaitState { it.ready && it.lastAgentText == "recovered" && it.loadingModels }
        details.assertTextContains("— · — · 上下文 —")
        server.loadLists()
        awaitState { it.ready && !it.loadingThreads && !it.loadingModels && it.models.size == 2 }
        ui.onNodeWithTag("chatTitle").assertTextContains("Device history")
        details.assertTextContains("base · — · 上下文 —")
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
        text("提交").assertIsNotEnabled()
        text("B\nSecond").performScrollTo().performClick()
        text("提交").assertIsNotEnabled()
        ui.onNodeWithTag("answer:notes").performScrollTo().performTextReplacement("custom")
        text("提交").assertIsEnabled().performClick()
        server.expectFixture("answered")
        awaitState { it.requests.isEmpty() }
        server.sendFixture("approval")
        awaitState { it.requests.size == 1 }
        text("pwd").assertIsDisplayed()
        text("拒绝").performClick()
        server.expectFixture("commandDeclined")
        awaitState { it.requests.isEmpty() && it.ready }
        icon("中断").assertIsDisplayed().assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        val interrupt = server.reply("turn/interrupt", "{}")
        assertEquals("t", interrupt.getValue("threadId").jsonPrimitive.content)
        assertEquals("r", interrupt.getValue("turnId").jsonPrimitive.content)
        server.send("""{"method":"turn/completed","params":{"threadId":"t",
            "turn":{"id":"r","status":"interrupted","items":[]}}}""")
        awaitState { it.ready && !it.busy }
        ui.onNodeWithTag("chatExecution").assertTextContains("已中断").assertIsDisplayed()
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
        fun openDelete() {
            icon("会话操作").performClick()
            text("删除所选").performClick()
            text("删除").assertIsEnabled()
        }
        openDelete()
        server.sendFixture("archived")
        awaitState { it.checkedThreads == setOf("first", "second") }
        text("删除").assertIsNotEnabled()
        text("取消").performClick()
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
        text("模型：base").assertIsDisplayed()
        text("模型：base").performClick()
        text("m").performClick()
        text("思考档位：low").assertIsDisplayed()
        text("思考档位：low").performClick()
        text("high").performClick()
        text("保存").performClick()
        awaitState { it.threadChoices["t"]?.model == "m" && it.threadChoices["t"]?.effort == "high" }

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
