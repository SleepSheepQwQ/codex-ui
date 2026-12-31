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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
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
import dev.codexui.state.toggleThreadCheck
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.AppContent
import dev.codexui.ui.CodexApp
import dev.codexui.ui.HistoryState
import dev.codexui.ui.Notice
import dev.codexui.ui.NoticeTone
import dev.codexui.ui.ThreadList
import dev.codexui.ui.conversation.Conversation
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
    fun offlineSettingsScrollAndReturnWithoutOpeningAConnection() {
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    Box {
                        Box(Modifier.width(280.dp).height(360.dp)) {
                            val system = Density(LocalDensity.current.density, fontScale = 1.5f)
                            CompositionLocalProvider(LocalDensity provides system) { CodexApp() }
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("composer").performTextReplacement("offline draft")
        ui.onNodeWithContentDescription("打开菜单").performClick()
        ui.onNodeWithTag("drawerList").performScrollToKey("SETTINGS")
        ui.onNodeWithTag("drawer:设置").performClick()
        ui.onNodeWithText("模型：未连接").assertIsNotEnabled()
        ui.onNodeWithText("推理强度：未连接").assertIsNotEnabled()
        ui.onNodeWithTag("endpoint").assertDoesNotExist()
        ui.onNodeWithTag("pluginCode").assertDoesNotExist()
        ui.onNodeWithText("显示与布局").performScrollTo().performClick()
        ui.onNodeWithTag("markdownToggle").assertIsOn().performClick()
        ui.onNodeWithContentDescription("返回设置").performClick()
        ui.onNodeWithText("显示与布局").assertIsDisplayed()
        ui.onNodeWithText("显示与布局").performClick()
        ui.onNodeWithTag("markdownToggle").assertIsOn()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("连接管理").performScrollTo().performClick()
        ui.onNodeWithTag("endpoint").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("返回设置").performClick()
        ui.onNodeWithText("脚本与插件").performScrollTo().performClick()
        ui.onNodeWithTag("pluginCode").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("返回设置").performClick()
        ui.onNodeWithText("脚本与插件").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回对话").performClick()
        ui.onNodeWithTag("composer").assertTextContains("offline draft")
        ui.onNodeWithContentDescription("发送").assertIsNotEnabled()
        ui.onNodeWithTag("endpoint").assertExists()
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun previewWindowAndControlsFollowNightMode() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Never override the regular app's mode or the device-wide preference.
        val label = when (context.packageName) {
            "dev.codexui.preview.perf" -> "Codex UI Perf"
            "dev.codexui.preview.chat" -> "Codex UI Chat"
            "dev.codexui.preview.settings" -> "Codex UI Settings"
            "dev.codexui.preview.layout" -> "Codex UI Layout"
            "dev.codexui.preview" -> "Codex UI Preview"
            else -> null
        }
        assumeTrue(label != null)
        assertEquals("${context.packageName}.test", instrumentation.context.packageName)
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
                ui.onNodeWithTag("drawer:设置").assertIsEnabled().performClick()
                ui.onNodeWithText("显示与布局").performScrollTo().assertIsDisplayed()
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
        val first = ui.onNodeWithTag("drawer:新建对话").fetchSemanticsNode().boundsInRoot
        val next = ui.onNodeWithTag("drawer:对话列表").fetchSemanticsNode().boundsInRoot
        assertEquals(first.top, next.top, 1f)
        assertTrue(first.right < next.left)
        ui.runOnIdle { scale.value = DisplayScale.decode(mapOf("SETTINGS_BUTTON" to 130)) }
        assertTrue(height("设置") > settings)
        assertEquals(history, height("对话列表"), 1f)
        ui.runOnIdle { scale.value = DisplayScale().withControls(80).withLocal(Element.SETTINGS_BUTTON, 80) }
        assertTrue(height("设置") >= 48f * ui.activity.resources.displayMetrics.density - 1f)
        ui.onNodeWithTag("drawer:设置").performClick()
        ui.onNodeWithText("显示与布局").performScrollTo().assertIsDisplayed()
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
        ui.onNodeWithTag("drawerList").performScrollToKey("PLUGINS")
        ui.onNodeWithTag("drawer:插件").assertIsDisplayed().assertIsEnabled().performClick()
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
                                        onToggleCheck = { state.value = state.value.toggleThreadCheck(it) },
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
        // Tap the top margin, outside the painted checkbox.
        check.assertIsOn().performTouchInput { click(Offset(center.x, 2f)) }
        check.assertDoesNotExist()
        assertEquals(before, title.fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun narrowActivityHighlightsOnlyTheFailedResultInBothThemes() {
        val dark = mutableStateOf(false)
        val items = listOf(
            StreamItem("1", "commandExecution", "one", "t", true, "completed"),
            StreamItem("2", "commandExecution", "two", "t", true, "failed"),
            StreamItem("3", "commandExecution", "three", "t", true, "declined"),
            StreamItem("4", "commandExecution", "four", "t", true, "interrupted"),
            StreamItem("5", "commandExecution", "five", "t", false, "inProgress"),
            StreamItem("6", "agentMessage", "Reply", "t", true),
        )
        val state = mutableStateOf(ConversationState(items = items.associateBy { it.key }))
        lateinit var palette: ColorScheme
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(dark.value)) {
                    CodexUiTheme {
                        val colors = MaterialTheme.colorScheme
                        SideEffect { palette = colors }
                        Box(Modifier.width(280.dp)) {
                            val system = Density(LocalDensity.current.density, fontScale = 1.6f)
                            CompositionLocalProvider(LocalDensity provides system) { Conversation(state.value) }
                        }
                    }
                }
            }
        }
        val strip = ui.onNodeWithTag("activityStrip")
        val prefix = "命令 ×5 · 1 项失败 · 1 项已拒绝 · 1 项已中断"
        for (night in listOf(false, true)) {
            ui.runOnIdle {
                dark.value = night
                state.value = ConversationState(items = items.associateBy { it.key })
            }
            val colors = ui.runOnIdle { palette }
            val summary = "$prefix · 进行中"
            strip.assertTextContains(summary)
            assertEquals("已收起", strip.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
            checkText(summary, colors.surfaceVariant)
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(summary, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertTrue(layout.lineCount > 1 && !layout.hasVisualOverflow)
            val error = layout.layoutInput.text.spanStyles.single { it.item.color == colors.error }
            assertEquals("1 项失败", summary.substring(error.start, error.end))
            assertTrue(strip.fetchSemanticsNode().boundsInRoot.right <=
                ui.onNodeWithContentDescription("复制原文").fetchSemanticsNode().boundsInRoot.left)
            strip.performClick()
            val chat = ui.onNodeWithTag("conversation")
            listOf("已完成" to colors.surfaceVariant, "失败" to colors.errorContainer,
                "已拒绝" to colors.tertiaryContainer, "已中断" to colors.tertiaryContainer,
                "进行中" to colors.surfaceVariant).forEachIndexed { i, (status, color) ->
                chat.performScrollToKey("tool:${items[i].key}")
                checkText("命令 · $status", color)
            }
            chat.performScrollToKey("strip:${items.first().key}")
            strip.performClick()
            ui.runOnIdle {
                state.value = state.value.copy(finishedTurns = mapOf("t" to "failed"),
                    items = items.map { it.copy(completed = true) }.associateBy { it.key })
            }
            checkText("$prefix · 回合失败", colors.surfaceVariant)
        }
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
            checkText(reply, colors.background)
            val question = ui.onNodeWithContentDescription("你").fetchSemanticsNode().boundsInRoot
            val answer = ui.onNodeWithContentDescription("Codex").fetchSemanticsNode().boundsInRoot
            assertTrue(question.left > answer.left && question.width < answer.width)
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(reply).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue(layouts.single().let { it.lineCount > 1 && !it.hasVisualOverflow })
            val strip = ui.onNodeWithTag("activityStrip")
            val toggle = strip.fetchSemanticsNode().boundsInRoot
            val copy = ui.onNodeWithContentDescription("复制原文").fetchSemanticsNode().boundsInRoot
            assertTrue(toggle.top >= answer.bottom && toggle.right <= copy.left)
            assertEquals(toggle.center.y, copy.center.y, 1f)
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
