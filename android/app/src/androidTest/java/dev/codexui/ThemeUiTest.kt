package dev.codexui

import android.app.UiModeManager
import android.content.res.Configuration
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.ThreadSummary
import dev.codexui.ui.AppContent
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.HistoryState
import dev.codexui.ui.Notice
import dev.codexui.ui.NoticeTone
import dev.codexui.ui.ThreadList
import dev.codexui.ui.conversation.ActivityExpansion
import dev.codexui.ui.conversation.ActivityStrip
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.ConversationRow
import dev.codexui.ui.settings.DisplayLayout
import dev.codexui.ui.settings.DisplayScale
import dev.codexui.ui.settings.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ThemeUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun offlineDemoKeepsOutputAndRestoresDraft() {
        ui.onNodeWithTag("composer").performTextReplacement("原来的草稿")
        ui.onNodeWithText("离线体验").performClick()
        ui.onNodeWithTag("composer").assertDoesNotExist()
        ui.onNodeWithText("暂停").performClick()
        ui.onNodeWithTag("activityToggleAll").performClick()
        ui.onNodeWithText("查看输出").performClick()
        ui.onNodeWithText("预期 50 秒", substring = true).assertIsDisplayed()
        ui.onNodeWithText("中断").performClick()
        ui.onNodeWithText("回合已中断").assertIsDisplayed()
        ui.onNodeWithText("重新播放").performClick()
        ui.onNodeWithText("暂停").performClick()
        ui.onNodeWithText("继续").performClick()
        ui.mainClock.advanceTimeBy(15_000)
        ui.onNodeWithText("重新播放").assertIsDisplayed()
        ui.onNodeWithText("再次测试", substring = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("显示与布局").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("收起输出").assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithTag("composer").assertTextContains("原来的草稿")
        ui.onNodeWithContentDescription("发送").assertIsNotEnabled()
        ui.onNodeWithContentDescription("连接状态：未连接").assertIsDisplayed()
        ui.onNodeWithTag("activityStrip").assertDoesNotExist()
    }

    @Test
    fun processAndOutputToggleOnConsecutiveFrames() {
        ui.onNodeWithText("离线体验").performClick()
        ui.onNodeWithText("暂停").performClick()
        val strip = ui.onNodeWithTag("activityToggleAll")
        val open = ui.onNodeWithText("查看输出")
        val output = ui.onNodeWithText("预期 50 秒", substring = true)
        ui.mainClock.autoAdvance = false
        try {
            strip.performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            open.assertIsDisplayed().performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            val first = output.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            ui.onNodeWithText("收起输出").performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            output.assertDoesNotExist()
            open.assertIsDisplayed().performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            assertEquals(first, output.fetchSemanticsNode().boundsInRoot)
            ui.mainClock.advanceTimeBy(300)
            assertEquals(first, output.fetchSemanticsNode().boundsInRoot)
            strip.performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            output.assertDoesNotExist()
            ui.onNodeWithText("收起输出").assertDoesNotExist()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test
    fun newestActivityStaysVisibleWhileReviewingEarlierSteps() {
        val earlier = List(16) {
            StreamItem("s$it", if (it % 2 == 0) "webSearch" else "reasoning", completed = true)
        }
        val commands = List(10) { StreamItem("c$it", "commandExecution", completed = true) }
        val steps = mutableStateOf(earlier)
        val expansion = mutableStateOf(ActivityExpansion.Closed)
        val large = mutableStateOf(false)
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    Box {
                        Box(Modifier.width(if (large.value) 156.dp else 240.dp)) {
                            val density = Density(LocalDensity.current.density, if (large.value) 1.8f else 1f)
                            CompositionLocalProvider(LocalDensity provides density) {
                                ActivityStrip(ConversationRow(null, steps.value), expansion.value,
                                    if (large.value) "interrupted" else null) { expansion.value = it }
                            }
                        }
                    }
                }
            }
        }
        val strip = ui.onNodeWithTag("activityToggleAll")
        val history = ui.onNodeWithTag("activityHistory", useUnmergedTree = true)
        fun full(index: Int, text: String) {
            val label = ui.onNodeWithTag("activitySegment:$index")
                .assertTextContains(text).assertIsDisplayed().fetchSemanticsNode()
            assertEquals(label.size.width.toFloat(), label.boundsInRoot.width, 1f)
            assertEquals(label.size.height.toFloat(), label.boundsInRoot.height, 1f)
            val results = mutableListOf<TextLayoutResult>()
            ui.onNodeWithTag("activitySegment:$index").performSemanticsAction(
                SemanticsActions.GetTextLayoutResult
            ) { it(results) }
            // Foundation 1.7.4 rebuilds the semantics MultiParagraph at the
            // parent's maxWidth, paired with the original, tighter layoutSize.
            // Check the actual line extents, not that paragraph's box width.
            val layout = results.single()
            assertEquals(text, layout.layoutInput.text.text)
            assertTrue("$text exceeds ${layout.size}", !layout.didOverflowHeight)
            assertEquals(text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            for (line in 0 until layout.lineCount) {
                val left = layout.getLineLeft(line)
                val right = layout.getLineRight(line)
                assertTrue("$text line $line: $left..$right in ${layout.size}",
                    !layout.isLineEllipsized(line) && left >= -1f && right <= layout.size.width + 1f)
            }
        }
        full(0, "推理")
        full(1, "网页搜索")
        val first = ui.onNodeWithTag("activitySegment:0").fetchSemanticsNode().boundsInRoot
        assertTrue(first.right <= history.fetchSemanticsNode().boundsInRoot.left)
        history.performTouchInput { swipeLeft() }
        ui.waitForIdle()
        assertTrue(history.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > 0)
        full(0, "推理")
        assertEquals(first, ui.onNodeWithTag("activitySegment:0").fetchSemanticsNode().boundsInRoot)
        ui.mainClock.autoAdvance = false
        try {
            fun update(items: List<StreamItem>) {
                ui.runOnUiThread { steps.value = items }
                ui.mainClock.advanceTimeByFrame()
            }
            update(earlier + commands.take(9))
            full(0, "命令 ×9")
            update(earlier + commands)
            full(0, "命令 ×10")
            update(earlier + commands.take(9) + commands.last().copy(status = "failed"))
            full(0, "命令")
            ui.onNodeWithTag("activitySegment:1").assertTextContains("命令 ×9")
            ui.onNodeWithContentDescription("命令 · 失败").assertIsDisplayed()
            ui.onNodeWithText("1 项失败").assertIsDisplayed()
            update(earlier + commands)
            ui.onNodeWithText("1 项失败").assertDoesNotExist()
            ui.onNodeWithTag("activitySegment:17").assertDoesNotExist()
            full(0, "命令 ×10")
            ui.runOnUiThread { large.value = true }
            update(earlier + commands + StreamItem("search", "webSearch"))
            full(0, "网页搜索")
            ui.onNodeWithText("回合已中断").assertIsDisplayed()
            repeat(2) {
                strip.performSemanticsAction(SemanticsActions.OnClick)
                ui.mainClock.advanceTimeByFrame()
                assertEquals(it == 0, expansion.value.defaultOpen)
                full(0, "网页搜索")
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test
    fun activityTapsOnlyToggleTheirOwnGroupOrTheRightArrow() {
        val items = listOf(
            StreamItem("old", "commandExecution", "older command", "t", true),
            StreamItem("r", "reasoning", "summary", "t", true),
            StreamItem("s", "webSearch", "search query", "t", true),
            StreamItem("a", "commandExecution", "first command", "t", true),
            StreamItem("b", "commandExecution", "second command", "t", true),
        )
        val state = ConversationState(threadId = "test", items = items.associateBy { it.key })
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent { CodexUiTheme { Conversation(state) } }
        }
        val commands = ui.onNodeWithTag("activitySegment:0")
        val search = ui.onNodeWithTag("activitySegment:1")
        val reasoning = ui.onNodeWithTag("activitySegment:2")
        val all = ui.onNodeWithTag("activityToggleAll")
        val target = ui.activity.resources.displayMetrics.density * 48f - 1
        for (button in listOf(commands, search, all)) {
            val bounds = button.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.height >= target && bounds.width >= target)
        }
        commands.assertTextContains("命令 ×2").performTouchInput { click() }
        commands.assertIsSelected()
        ui.onNodeWithText("first command").assertIsDisplayed()
        ui.onNodeWithText("second command").assertIsDisplayed()
        ui.onNodeWithText("older command").assertDoesNotExist()
        ui.onNodeWithText("search query").assertDoesNotExist()
        reasoning.assertHasNoClickAction().performTouchInput { click() }
        ui.onNodeWithText("summary").assertDoesNotExist()
        commands.assertIsSelected()
        search.performTouchInput { click() }
        ui.onNodeWithText("search query").assertIsDisplayed()
        ui.onNodeWithText("first command").assertIsDisplayed()
        commands.performClick()
        ui.onNodeWithText("first command").assertDoesNotExist()
        ui.onNodeWithText("search query").assertIsDisplayed()
        all.performTouchInput { click() }
        for (item in items) ui.onNodeWithText(item.text).assertIsDisplayed()
        search.performClick()
        ui.onNodeWithText("search query").assertDoesNotExist()
        ui.onNodeWithText("older command").assertIsDisplayed()
        all.performClick()
        ui.onNodeWithText("search query").assertIsDisplayed()
        all.performClick()
        for (item in items) ui.onNodeWithText(item.text).assertDoesNotExist()
    }

    @Test
    fun offlineListPreviewsMarkdownAndKeepsSelectionSeparateFromPlayback() {
        fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("离线体验").performClick()
        ui.onNodeWithText("暂停").performClick()
        ui.onNodeWithTag("activityToggleAll").performClick()
        ui.onNodeWithText("查看输出").performClick()
        ui.onNodeWithContentDescription("示例列表").performClick()
        ui.onNodeWithTag("threadTitle:format").performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(hasText("50 秒")).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithTag("replyTable").assertIsDisplayed()
        ui.onNodeWithContentDescription("复制代码").assertIsDisplayed()
        ui.onNodeWithText("关闭").performClick()
        ui.onNodeWithTag("threadTitle:failure").performClick()
        ui.onNodeWithText("1 项失败").assertIsDisplayed()
        ui.onNodeWithText("回合失败").assertIsDisplayed()
        ui.onNodeWithText("关闭").performClick()
        ui.onNodeWithTag("threadTitle:offline-demo").performTouchInput { longClick() }
        val list = ui.onNodeWithTag("threadList")
        list.performScrollToKey("thread:case-200")
        ui.onNodeWithTag("threadTitle:case-200").performClick()
        ui.onNodeWithTag("threadCheck:case-200").assertIsOn()
        list.performScrollToKey("actions")
        ui.onNodeWithTag("threadCheck:offline-demo").assertIsOn()
        ui.onNodeWithText("已选 2 个会话").assertIsDisplayed()
        ui.onNodeWithContentDescription("会话操作").performClick()
        ui.onNodeWithText("归档所选").assertDoesNotExist()
        ui.onNodeWithText("删除所选").assertDoesNotExist()
        ui.onNodeWithText("全选").performClick()
        ui.onNodeWithText("已选 200 个会话").assertIsDisplayed()
        back()
        ui.onNodeWithTag("threadCheck:offline-demo").assertDoesNotExist()
        back()
        ui.onNodeWithText("继续").assertIsDisplayed()
        ui.onNodeWithText("收起输出").assertIsDisplayed()
        ui.onNodeWithContentDescription("退出体验").performClick()
        ui.onNodeWithContentDescription("发送").assertIsNotEnabled()
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun previewWindowAndControlsFollowNightMode() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Never override the regular app's mode or the device-wide preference.
        val labels = mapOf(
            "dev.codexui.preview" to "Codex UI Preview",
            "dev.codexui.preview.layout" to "Codex UI Layout",
            "dev.codexui.preview.demo" to "Codex UI Demo",
            "dev.codexui.preview.markdown" to "Codex UI Markdown",
            "dev.codexui.preview.instant" to "Codex UI Instant",
            "dev.codexui.preview.agentfix" to "Codex UI Agent Fix",
        )
        assumeTrue(context.packageName in labels)
        assertEquals("${context.packageName}.test", instrumentation.context.packageName)
        val label = labels.getValue(context.packageName)
        assertEquals(label, context.applicationInfo.loadLabel(context.packageManager).toString())
        val modes = checkNotNull(context.getSystemService(UiModeManager::class.java))
        try {
            for (dark in listOf(false, true)) {
                modes.setApplicationNightMode(if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
                ui.waitUntil(10_000) {
                    (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                        if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                }
                instrumentation.waitForIdleSync()
                val background = if (dark) Color(0xFF101416) else Color(0xFFF7F8F8)
                ui.activityRule.scenario.onActivity {
                    val window = it.window
                    assertEquals(background.toArgb(), window.statusBarColor)
                    assertEquals(background.toArgb(), window.navigationBarColor)
                    assertLightSystemBars(window, expected = !dark)
                }
                checkText("输入消息", if (dark) Color(0xFF171C1F) else background)
                ui.onNodeWithText("连接").assertIsEnabled()
                checkText("连接", if (dark) Color(0xFFB9CFDE) else Color(0xFF425362))
                ui.onNodeWithContentDescription("连接状态：未连接").assertIsDisplayed()
                ui.onNodeWithContentDescription("打开菜单").performClick()
                ui.onNodeWithText("未连接 · 连接后可新建和查看对话").assertIsDisplayed()
                ui.onNodeWithTag("drawer:新建对话").assertIsNotEnabled().assertIsNotSelected()
                ui.onNodeWithTag("drawer:对话列表").assertIsNotEnabled()
                ui.onNodeWithTag("drawer:连接管理").assertIsEnabled()
                checkText("连接管理", if (dark) Color(0xFF171C1F) else background)
                ui.onNodeWithTag("drawer:设置").assertIsEnabled().performClick()
                ui.onNodeWithText("显示与布局").assertIsDisplayed()
                ui.onNodeWithContentDescription("打开菜单").performClick()
                ui.onNodeWithTag("drawer:设置").assertIsSelected()
                ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
                ui.onNodeWithContentDescription("返回对话").performClick()
                ui.onNodeWithText("连接").assertIsEnabled()
            }
        } finally {
            modes.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
            instrumentation.waitForIdleSync()
        }
    }

    @Suppress("DEPRECATION")
    private fun assertLightSystemBars(window: Window, expected: Boolean) {
        // Through Android 14, PhoneWindow applies XML light-bar attributes to
        // the decor view only. The insets getter then reports 0 even in light mode.
        val status: Boolean
        val navigation: Boolean
        if (Build.VERSION.SDK_INT >= 35) {
            val flags = checkNotNull(window.insetsController).systemBarsAppearance
            status = flags and WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS != 0
            navigation = flags and WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS != 0
        } else {
            val flags = window.decorView.systemUiVisibility
            status = flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR != 0
            navigation = flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR != 0
        }
        assertEquals("Light status bar", expected, status)
        assertEquals("Light navigation bar", expected, navigation)
    }

    @Test
    fun menuNavigatesAndDismissesOnTheFirstFrame() {
        val menu = ui.onNodeWithContentDescription("打开菜单")
        val sheet = ui.onNodeWithTag("drawer")
        val scrim = ui.onNodeWithTag("drawerScrim")
        val settings = ui.onNodeWithTag("drawer:设置")
        val input = ui.onNodeWithTag("composer")
        fun checkClosed() {
            sheet.assertDoesNotExist()
            scrim.assertDoesNotExist()
            settings.assertDoesNotExist()
        }
        fun open() {
            menu.performSemanticsAction(SemanticsActions.OnClick)
            ui.mainClock.advanceTimeByFrame()
            sheet.assertIsDisplayed()
            scrim.assertIsDisplayed()
            settings.assertIsDisplayed().assertIsEnabled()
            // Background actions must not be reachable through accessibility.
            menu.assertDoesNotExist()
            input.assertDoesNotExist()
        }

        checkClosed()
        ui.mainClock.autoAdvance = false
        try {
            open()
            val first = sheet.fetchSemanticsNode().boundsInRoot
            val firstItem = settings.fetchSemanticsNode().boundsInRoot
            assertEquals(0f, first.left, 1f)
            assertEquals(first.right, scrim.fetchSemanticsNode().boundsInRoot.left, 1f)
            settings.performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            checkClosed()
            ui.onNodeWithText("显示与布局").assertIsDisplayed()
            ui.onNodeWithContentDescription("返回对话").performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            input.assertIsDisplayed()
            ui.onNodeWithText("显示与布局").assertDoesNotExist()

            open()
            ui.mainClock.advanceTimeBy(500)
            assertEquals(first, sheet.fetchSemanticsNode().boundsInRoot)
            assertEquals(firstItem, settings.fetchSemanticsNode().boundsInRoot)
            scrim.performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            checkClosed()
            input.performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            input.assertIsFocused()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test
    fun menuBackRestoresFocusAndLeavesSlashSuggestionsOpen() {
        val input = ui.onNodeWithTag("composer")
        val menu = ui.onNodeWithContentDescription("打开菜单")
        fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        val endpoint = ui.onNodeWithTag("endpoint")
        endpoint.performClick().assertIsFocused()
        menu.performClick()
        ui.onNodeWithTag("drawer:新建对话").assertIsNotEnabled().performTouchInput { click() }
        ui.onNodeWithTag("drawer").assertIsDisplayed()
        back()
        endpoint.assertIsFocused()

        val token = ui.onNodeWithTag("connectionToken")
        token.performClick().assertIsFocused()
        menu.performClick()
        ui.onNodeWithTag("drawerScrim").performTouchInput { click() }
        token.assertIsFocused()

        input.performTextReplacement("/help")
        ui.onNodeWithTag("commandMenu").assertIsDisplayed()
        menu.performClick()
        back()
        ui.onNodeWithTag("drawerScrim").assertDoesNotExist()
        ui.onNodeWithTag("commandMenu").assertIsDisplayed()
        input.assertIsFocused().assertTextContains("/help")
        back()
        ui.onNodeWithTag("commandMenu").assertDoesNotExist()
        input.assertTextContains("/help")
    }

    @Test
    fun floatingMenusAndDialogsAreVisibleAtTheirFinalState() {
        ui.onNodeWithContentDescription("打开菜单").assertIsDisplayed()
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithContentDescription("打开菜单").performClick()
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("drawer:设置").performClick()
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithText("显示与布局").performClick()
            ui.mainClock.advanceTimeByFrame()
            val editor = ui.assertInstantWindow(ui.onNodeWithTag("elementPicker"))
            ui.onNodeWithTag("elementPicker").performClick()
            ui.mainClock.advanceTimeByFrame()

            val item = ui.onNodeWithText("用户消息 · 100%")
            val popup = ui.assertInstantWindow(item, parent = editor)
            val option = item.fetchSemanticsNode().boundsInRoot
            ui.mainClock.advanceTimeBy(500)
            assertEquals(option, item.fetchSemanticsNode().boundsInRoot)

            item.performClick()
            ui.mainClock.advanceTimeByFrame()
            item.assertDoesNotExist()
            ui.assertWindowRemoved(popup)
            ui.onNodeWithText("取消").performClick()
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("elementPicker").assertDoesNotExist()
            ui.assertWindowRemoved(editor)
            ui.onNodeWithContentDescription("返回对话").performClick()
            ui.mainClock.advanceTimeByFrame()

            ui.onNodeWithTag("composer").assertIsDisplayed().performTextReplacement("/help")
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithContentDescription("执行命令").assertIsEnabled().performClick()
            ui.mainClock.advanceTimeByFrame()
            val help = ui.assertInstantWindow(ui.onNodeWithText("斜杠命令"))
            ui.onNodeWithText("关闭").performClick()
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithText("斜杠命令").assertDoesNotExist()
            ui.assertWindowRemoved(help)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test
    fun controlsKeepFirstFramePaintAndGeometry() {
        val endpoint = ui.onNodeWithTag("endpoint")
        val label = ui.onNodeWithText("app-server 地址", useUnmergedTree = true)
        val token = ui.onNodeWithTag("connectionToken")
        val tokenLabel = ui.onNodeWithText("WebSocket capability token（可选）", useUnmergedTree = true)
        val originalLabel = tokenLabel.fetchSemanticsNode().boundsInRoot
        val addressLabel = label.fetchSemanticsNode().boundsInRoot
        ui.mainClock.autoAdvance = false
        try {
            token.performTouchInput { click() }
            ui.mainClock.advanceTimeByFrame()
            token.assertIsFocused()
            assertEquals(originalLabel, tokenLabel.fetchSemanticsNode().boundsInRoot)
            ui.mainClock.advanceTimeBy(300)
            assertEquals(originalLabel, tokenLabel.fetchSemanticsNode().boundsInRoot)
            assertEquals(addressLabel, label.fetchSemanticsNode().boundsInRoot)
            endpoint.assertIsDisplayed()
        } finally {
            ui.mainClock.autoAdvance = true
        }

        ui.onNodeWithContentDescription("打开菜单").performClick()
        ui.onNodeWithTag("drawer:设置").performClick()
        ui.onNodeWithText("显示与布局").performClick()
        val toggle = ui.onNodeWithTag("markdownToggle").assertIsOn()
        val save = ui.onNodeWithTag("saveScale").assertIsEnabled()
        val slider = ui.onNodeWithTag("globalScale")
        val thumb = ui.onNodeWithTag("globalScale:thumb", useUnmergedTree = true)
        val size = thumb.fetchSemanticsNode().boundsInRoot.size
        val buttonBounds = save.fetchSemanticsNode().boundsInRoot
        fun buttonColor() = save.captureToImage().toPixelMap().let { it[it.width / 4, it.height / 4] }
        fun checkPixels(): List<Int> {
            val image = toggle.captureToImage().toPixelMap()
            // Only sample the square containing the check, not the changing label.
            return List(image.height * image.height) { i -> image[i % image.height, i / image.height].toArgb() }
        }
        val checked = checkPixels()
        val idle = buttonColor()
        ui.mainClock.autoAdvance = false
        try {
            toggle.performSemanticsAction(SemanticsActions.OnClick)
            ui.mainClock.advanceTimeByFrame()
            toggle.assertIsOff()
            val unchecked = checkPixels()
            assertTrue(checked != unchecked)
            ui.mainClock.advanceTimeBy(300)
            assertEquals(unchecked, checkPixels())

            save.performTouchInput { down(center) }
            ui.mainClock.advanceTimeByFrame()
            val pressed = buttonColor()
            assertTrue(pressed != idle)
            assertEquals(buttonBounds, save.fetchSemanticsNode().boundsInRoot)
            ui.mainClock.advanceTimeBy(300)
            assertEquals(pressed, buttonColor())
            save.performTouchInput { cancel() }
            ui.mainClock.advanceTimeByFrame()
            assertEquals(idle, buttonColor())

            slider.performTouchInput { down(center); moveTo(Offset(width * 0.8f, center.y)) }
            ui.mainClock.advanceTimeByFrame()
            assertEquals(size, thumb.fetchSemanticsNode().boundsInRoot.size)
            slider.performTouchInput { up() }
            ui.mainClock.advanceTimeByFrame()
            assertEquals(size, thumb.fetchSemanticsNode().boundsInRoot.size)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.onNodeWithText("取消").performClick()
    }

    @Test
    fun drawerItemsRespectIndependentScaleAndTouchTargets() {
        val scale = mutableStateOf(DisplayScale())
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    DisplayLayout(scale.value) { AppContent(viewModel(), openDisplay = {}) }
                }
            }
        }
        ui.onNodeWithContentDescription("打开菜单").performClick()
        fun height(label: String) = ui.onNodeWithTag("drawer:$label")
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot.height
        val settings = height("设置")
        val history = height("对话列表")
        ui.runOnIdle { scale.value = DisplayScale.decode(mapOf("SETTINGS_BUTTON" to 130)) }
        assertTrue(height("设置") > settings)
        assertEquals(history, height("对话列表"), 1f)
        ui.runOnIdle { scale.value = DisplayScale().withControls(80).withLocal(Element.SETTINGS_BUTTON, 80) }
        assertTrue(height("设置") >= 48f * ui.activity.resources.displayMetrics.density - 1f)
        ui.onNodeWithTag("drawer:设置").performClick()
        ui.onNodeWithText("显示与布局").assertIsDisplayed()
    }

    @Test
    fun shortDrawerScrollsToPluginsAtLargeScale() {
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    Box(Modifier.width(280.dp).height(240.dp)) {
                        val system = Density(LocalDensity.current.density, fontScale = 1.6f)
                        CompositionLocalProvider(LocalDensity provides system) {
                            DisplayLayout(DisplayScale().withControls(130)) {
                                AppContent(viewModel(), openDisplay = {})
                            }
                        }
                    }
                }
            }
        }
        ui.onNodeWithContentDescription("打开菜单").performClick()
        ui.onNodeWithTag("drawer:插件").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        ui.onNodeWithText("插件脚本").assertIsDisplayed()
    }

    @Test
    fun globalAndLocalScalingChangeOnlyTheExpectedMessages() {
        val scale = mutableStateOf(DisplayScale())
        val items = listOf(
            StreamItem("u", "userMessage", "User"),
            StreamItem("a", "agentMessage", "Assistant"),
            StreamItem("c", "commandExecution", "command"),
        )
        val state = ConversationState(items = items.associateBy { it.key })
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme { DisplayLayout(scale.value) { Conversation(state) } }
            }
        }
        fun height(text: String) = ui.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.height
        val user = height("User")
        val reply = height("Assistant")
        ui.runOnIdle { scale.value = DisplayScale().withControls(80).withLocal(Element.ACTIVITY, 80) }
        assertTrue(height("User") < user)
        assertTrue(height("Assistant") < reply)
        val minTarget = 48f * ui.activity.resources.displayMetrics.density
        assertTrue(ui.onNodeWithTag("activityStrip").fetchSemanticsNode().boundsInRoot.height >= minTarget - 1f)
        ui.runOnIdle { scale.value = DisplayScale().withLocal(Element.REPLY, 130) }
        assertEquals(user, height("User"), 1f)
        assertTrue(height("Assistant") > reply)
        ui.runOnIdle { scale.value = DisplayScale().withControls(130) }
        assertTrue(height("User") > user)
        ui.runOnIdle { scale.value = DisplayScale().withLink(false).withControls(80) }
        assertTrue(height("User") >= user - 1f)
        ui.runOnIdle { scale.value = DisplayScale(adaptive = true) }
        ui.onNodeWithTag("activityStrip").assertIsDisplayed()
    }

    @Test
    fun narrowHistoryKeepsTitleAndPreviewUsableDuringSelection() {
        val thread = ThreadSummary("narrow", name = "很长的会话标题".repeat(5), cwd = "/example")
        val state = mutableStateOf(ConversationState(connection = ConnectionStatus.CONNECTED, threads = listOf(thread)))
        val scale = DisplayScale().withControls(130).withLocal(Element.THREAD, 130)
            .withLocal(Element.CHECK, 130).withLocal(Element.MENU, 130).withLocal(Element.PREVIEW, 130)
        var previewed: String? = null
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    // Constrain the window before applying the app's density overrides.
                    Box {
                        Box(Modifier.width(280.dp)) {
                            val system = Density(LocalDensity.current.density, fontScale = 1.6f)
                            CompositionLocalProvider(LocalDensity provides system) {
                                DisplayLayout(scale) {
                                    ThreadList(
                                        state = HistoryState.from(state.value),
                                        onRefresh = {}, onMore = {},
                                        onPreview = { row, _ -> previewed = row.id },
                                        onCheck = { state.value = state.value.copy(checkedThreads = it) },
                                        onProcessChecked = { _, _ -> }, onConfigure = { _, _ -> },
                                        onSelect = { error("Selection and preview must not resume a thread") },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        val title = ui.onNodeWithTag("threadTitle:narrow")
        val check = ui.onNodeWithTag("threadCheck:narrow")
        val menu = ui.onNodeWithContentDescription("会话菜单")
        val preview = ui.onNodeWithContentDescription("预览")
        val before = title.fetchSemanticsNode().boundsInRoot
        val menuBounds = menu.fetchSemanticsNode().boundsInRoot
        val previewBounds = preview.fetchSemanticsNode().boundsInRoot
        check.assertDoesNotExist()
        title.performTouchInput { longClick() }
        val after = title.fetchSemanticsNode().boundsInRoot
        val checkBounds = check.assertIsOn().fetchSemanticsNode().boundsInRoot
        val target = 48f * ui.activity.resources.displayMetrics.density
        for (bounds in listOf(checkBounds, after, menuBounds, previewBounds)) {
            assertTrue("Too small: $bounds", bounds.width >= target - 1f && bounds.height >= target - 1f)
        }
        assertTrue(checkBounds.right <= after.left && after.right <= menuBounds.left)
        assertTrue(menuBounds.right <= previewBounds.left)
        assertEquals(target, after.left - before.left, 1f)
        assertEquals(before.right, after.right, 1f)
        assertEquals(menuBounds, menu.fetchSemanticsNode().boundsInRoot)
        assertEquals(previewBounds, preview.fetchSemanticsNode().boundsInRoot)
        preview.performClick()
        assertEquals(thread.id, previewed)
        ui.onNodeWithText("正在加载预览…").assertIsDisplayed()
        ui.onNodeWithText("关闭").performClick()
        // Tap the top margin, outside the painted checkbox.
        check.assertIsOn().performTouchInput { click(Offset(center.x, 2f)) }
        check.assertDoesNotExist()
        assertEquals(before, title.fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun conversationFollowsSystemTheme() {
        val dark = mutableStateOf(false)
        val reply = "Long reply with multiple lines. ".repeat(5)
        val items = listOf(
            StreamItem("1", "userMessage", "User question"),
            StreamItem("2", "agentMessage", reply),
            StreamItem("3", "commandExecution", "Tool command", output = "Tool output"),
        )
        val state = ConversationState(items = items.associateBy { it.key })
        lateinit var palette: ColorScheme
        // Reuse the activity's ComposeView without adding a test activity to the debug APK.
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(dark.value)) {
                    CodexUiTheme {
                        val colors = MaterialTheme.colorScheme
                        SideEffect { palette = colors }
                        Surface(color = colors.background) {
                            Column {
                                Notice("Recovering", NoticeTone.INFO)
                                Notice("Check delivery", NoticeTone.WARNING)
                                Notice("Request failed", NoticeTone.ERROR)
                                Conversation(state)
                            }
                        }
                    }
                }
            }
        }

        for (night in listOf(false, true)) {
            ui.runOnIdle { dark.value = night }
            val colors = ui.runOnIdle { palette }
            assertTrue(if (night) colors.background.luminance() < 0.1f else colors.background.luminance() > 0.8f)
            assertTrue(colors.secondaryContainer.luminance() > 0.5f)
            assertTrue(colors.primaryContainer.luminance() < 0.15f)
            assertTrue(colors.tertiaryContainer.red > colors.tertiaryContainer.green)
            assertTrue(colors.tertiaryContainer.green > colors.tertiaryContainer.blue)
            assertTrue(colors.errorContainer.red > colors.errorContainer.green)
            assertTrue(colors.surfaceVariant.blue > colors.surfaceVariant.red)
            checkText("Recovering", colors.surfaceVariant)
            checkText("Check delivery", colors.tertiaryContainer)
            checkText("Request failed", colors.errorContainer)
            checkText("User question", colors.secondaryContainer)
            checkText(reply, colors.primaryContainer)
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(reply).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue(layouts.single().let { it.lineCount > 1 && !it.hasVisualOverflow })
            val strip = ui.onNodeWithTag("activityToggleAll")
            ui.onNodeWithText("Tool command").assertDoesNotExist()
            strip.performClick()
            ui.onNodeWithText("查看输出").performClick()
            checkText("Tool output", colors.surfaceVariant)
            ui.onNodeWithText("收起输出").performClick()
            strip.performClick()
        }
    }

    // Check the rendered text area, not just the palette: swapping speakers or
    // overriding the inherited content color must also fail this test.
    private fun checkText(text: String, background: Color) {
        val pixels = ui.onNodeWithText(text, useUnmergedTree = true)
            .assertIsDisplayed().captureToImage().toPixelMap()
        val base = background.luminance()
        var matching = 0
        var contrasting = 0
        for (y in 0 until pixels.height step 2) {
            for (x in 0 until pixels.width step 2) {
                val pixel = pixels[x, y]
                if (abs(pixel.red - background.red) < 0.01f &&
                    abs(pixel.green - background.green) < 0.01f &&
                    abs(pixel.blue - background.blue) < 0.01f
                ) matching++
                val light = pixel.luminance()
                if ((maxOf(base, light) + 0.05f) / (minOf(base, light) + 0.05f) >= 4.5f) contrasting++
            }
        }
        assertTrue("Wrong background for $text", matching > pixels.width * pixels.height / 8)
        assertTrue("Low text contrast for $text", contrasting >= 10)
    }
}
