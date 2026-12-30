package dev.codexui

import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.codexui.domain.ConversationState
import dev.codexui.domain.MAX_TOOL_OUTPUT
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.withToolOutput
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.conversation.ContinuousOutput
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.ReplyBlock
import dev.codexui.ui.conversation.outputRanges
import dev.codexui.ui.conversation.parseReply
import dev.codexui.ui.settings.DisplayLayout
import dev.codexui.ui.settings.DisplayScale
import dev.codexui.ui.settings.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private class TestClipboard : ClipboardManager {
    var value: AnnotatedString? = null
    override fun getText() = value
    override fun setText(annotatedString: AnnotatedString) { value = annotatedString }
}

// Exercise real long presses without opening the device's system text menu.
private class SelectionToolbar : TextToolbar {
    var copySelection: (() -> Unit)? = null
    override val status get() = if (copySelection == null) TextToolbarStatus.Hidden else TextToolbarStatus.Shown
    override fun hide() { copySelection = null }
    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) { copySelection = onCopyRequested }
}

@RunWith(AndroidJUnit4::class)
class MarkdownUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun waitFor(text: String) {
        ui.waitUntil(10_000) { ui.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1 }
    }

    @Test fun plainRepliesSkipParsingUntilMarkupAndResetOnCorrection() {
        val clipboard = TestClipboard()
        val parses = AtomicInteger()
        val measure: (String) -> List<ReplyBlock> = { parses.incrementAndGet(); parseReply(it) }
        val reply = mutableStateOf(StreamItem("a", "agentMessage", "回复", "turn"))
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    CodexUiTheme {
                        val item = reply.value
                        Conversation(ConversationState(items = mapOf(item.key to item)), parse = measure)
                    }
                }
            }
        }
        fun show(source: String, visible: String, completed: Boolean = false) {
            ui.runOnIdle { reply.value = reply.value.copy(body = StreamText.of(source), completed = completed) }
            waitFor(visible)
            ui.onNodeWithContentDescription("复制原文").performClick()
            assertEquals(source, ui.runOnIdle { clipboard.value?.text })
        }
        waitFor("回复")
        show("回复 123", "回复 123")
        assertEquals(0, parses.get())
        show("回复 123 **加粗**", "回复 123 加粗")
        assertEquals(1, parses.get())
        show("修正后的原文", "修正后的原文", completed = true)
        assertEquals(1, parses.get())
        show("打开 [文档](https://example.org)", "打开 文档", completed = true)
        assertEquals(2, parses.get())
    }

    @Test fun longPressCopiesSelectedWordWithoutReplacingTheWholeReplyAction() {
        val clipboard = TestClipboard()
        val toolbar = SelectionToolbar()
        val source = "left **selected** right"
        val items = listOf(
            StreamItem("u", "userMessage", "question"),
            StreamItem("a", "agentMessage", source, completed = true),
        )
        val state = ConversationState(items = items.associateBy { it.key })
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CompositionLocalProvider(LocalClipboardManager provides clipboard, LocalTextToolbar provides toolbar) {
                    CodexUiTheme { Conversation(state) }
                }
            }
        }
        waitFor("left selected right")
        ui.onNode(hasText("question") and hasAnyAncestor(hasContentDescription("你")), useUnmergedTree = true)
            .assertIsDisplayed()
        ui.onNode(hasText("left selected right") and hasAnyAncestor(hasContentDescription("Codex")),
            useUnmergedTree = true).performTouchInput { longClick() }
        ui.runOnIdle {
            checkNotNull(toolbar.copySelection) { "Selection did not offer Copy" }.invoke()
            assertEquals("selected", clipboard.value?.text)
        }
        ui.onNodeWithContentDescription("复制原文").performClick()
        assertEquals(source, ui.runOnIdle { clipboard.value?.text })
    }

    @Test fun continuousOutputScalesAndCopiesOneWordAcrossTwoBlocks() {
        val clipboard = TestClipboard()
        val toolbar = SelectionToolbar()
        val prefix = "x".repeat(379) + "\n"
        val word = "crossblock"
        val output = "$prefix$word suffix\n"
        val boundary = outputRanges(output).first().last + 1
        assertTrue(boundary in (prefix.length + 1) until (prefix.length + word.length))
        val local = mutableStateOf(130)
        val system = ui.activity.resources.displayMetrics.density
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    CompositionLocalProvider(LocalClipboardManager provides clipboard, LocalTextToolbar provides toolbar) {
                        DisplayLayout(DisplayScale().withControls(90).withLocal(Element.OUTPUT, local.value)) {
                            ContinuousOutput(output)
                        }
                    }
                }
            }
        }
        val text = ui.onNodeWithTag("continuousOutput")
        fun layout(percent: Int): TextLayoutResult {
            ui.runOnIdle { local.value = percent }
            val results = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val result = results.single()
            assertEquals(system * 0.9f * percent / 100f, result.layoutInput.density.density, 0.001f)
            return result
        }
        layout(130)
        val point = layout(80).getBoundingBox(boundary).center
        text.performTouchInput { longClick(point) }
        ui.runOnIdle {
            checkNotNull(toolbar.copySelection) { "Missing selection across output blocks" }.invoke()
            assertEquals(word, clipboard.value?.text)
        }
    }

    @Test fun narrowMarkdownCopiesExactTextAndConfirmsLinksInBothThemes() {
        val night = mutableStateOf(false)
        val copied = TestClipboard()
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        val url = "https://example.org/confirmed"
        val code = "  val x = " + "long".repeat(40) + "\n\n"
        val source = "[文档]($url)\n\n```kt\n$code```"
        val items = listOf(
            StreamItem("u", "userMessage", "**用户原文**"),
            StreamItem("c", "commandExecution", "demo", completed = true),
            StreamItem("a", "agentMessage", source, completed = true),
        )
        val state = ConversationState(items = items.associateBy { it.key })
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(night.value)) {
                    CodexUiTheme {
                        Box(Modifier.width(280.dp)) {
                            CompositionLocalProvider(
                                LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.6f),
                                LocalClipboardManager provides copied,
                                LocalUriHandler provides handler,
                            ) {
                                DisplayLayout(DisplayScale().withControls(80).withLocal(Element.REPLY, 80)
                                    .withLocal(Element.ACTIVITY, 80)) {
                                    Conversation(state)
                                }
                            }
                        }
                    }
                }
            }
        }
        waitFor("文档")
        for (dark in listOf(false, true)) {
            ui.runOnIdle { night.value = dark }
            ui.onNodeWithText("**用户原文**").assertIsDisplayed()
            ui.onNodeWithText("kt").assertIsDisplayed()
            val strip = ui.onNodeWithTag("activityStrip")
            val toggle = strip.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val min = 48 * ui.activity.resources.displayMetrics.density - 1
            assertTrue(toggle.width >= min && toggle.height >= min)
            for ((label, expected) in listOf("复制原文" to source, "复制代码" to code)) {
                val button = ui.onNodeWithContentDescription(label)
                val bounds = button.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("$label too small: $bounds", bounds.width >= min && bounds.height >= min)
                if (label == "复制原文") {
                    assertTrue(toggle.right <= bounds.left)
                    assertEquals(toggle.center.y, bounds.center.y, 1f)
                }
                button.performClick()
                assertEquals(expected, ui.runOnIdle { copied.value?.text })
                ui.onNodeWithText("demo").assertDoesNotExist()
            }
            strip.performClick()
            ui.onNodeWithText("demo").assertIsDisplayed()
            strip.performClick()
            val link = ui.onNodeWithText("文档")
            link.performTouchInput { click() }
            ui.onNodeWithText(url).assertIsDisplayed()
            assertTrue(opened.isEmpty())
            ui.onNodeWithText("取消").performClick()
            assertTrue(opened.isEmpty())
        }
        ui.onNodeWithText("文档").performTouchInput { click() }
        ui.onNodeWithText("打开").performClick()
        ui.runOnIdle { assertEquals(listOf(url), opened) }
        val pane = ui.onNodeWithTag("replyCode")
        pane.performTouchInput { swipeLeft() }
        assertTrue(pane.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > 0)
    }

    @Test fun toolCopyTracksTheVisibleItemAndWarnsBeforeCopyingATruncatedTail() {
        val clipboard = TestClipboard()
        val command = StreamItem("one", "commandExecution", "first", "r", output = "  a\n")
        val tail = "x".repeat(MAX_TOOL_OUTPUT - 1) + "\n"
        val second = StreamItem("two", "commandExecution", "second", "r").withToolOutput("omitted$tail")
        val reply = StreamItem("reply", "agentMessage", "**reply**", "r", completed = true)
        val items = mutableStateOf(listOf(command, second))
        val scale = DisplayScale().withLocal(Element.COMMAND, 90).withLocal(Element.OUTPUT, 80)
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                        DisplayLayout(scale) {
                            Conversation(ConversationState(items = items.value.associateBy { it.key }))
                        }
                    }
                }
            }
        }
        val strip = ui.onNodeWithTag("activityStrip")
        val copy = ui.onNodeWithContentDescription("复制输出")
        val copyTail = ui.onNodeWithContentDescription("复制输出末尾")
        copy.assertDoesNotExist()
        copyTail.assertDoesNotExist()
        strip.performClick()
        ui.onNodeWithText("输出过长，仅保留并复制末尾部分。").assertIsDisplayed()
        copyTail.performClick()
        assertEquals(tail, ui.runOnIdle { clipboard.value?.text })
        ui.onNodeWithText(tail).assertDoesNotExist()
        ui.onNodeWithTag("toggle:${second.key}").performClick()
        ui.onNodeWithTag("output:0:${second.key}").assertIsDisplayed()
        ui.onNodeWithText("连续选词").performClick()
        ui.onNodeWithText("选择输出末尾").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        ui.onNodeWithText(tail).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(ui.activity.resources.displayMetrics.density * 0.8f,
            layouts.single().layoutInput.density.density, 0.001f)
        ui.onNodeWithText("关闭").performClick()
        ui.onNodeWithTag("toggle:${second.key}").performClick()
        copyTail.performClick()
        assertEquals(tail, ui.runOnIdle { clipboard.value?.text })
        copy.performClick()
        assertEquals(command.output, ui.runOnIdle { clipboard.value?.text })
        val updated = command.withToolOutput("\t后续 😀\n\n", append = true)
        ui.runOnIdle { items.value = listOf(updated, second, reply) }
        waitFor("reply")
        copy.performClick()
        assertEquals(updated.output, ui.runOnIdle { clipboard.value?.text })
        ui.onNodeWithContentDescription("复制原文").performClick()
        assertEquals(reply.text, ui.runOnIdle { clipboard.value?.text })
        strip.performClick()
        copy.assertDoesNotExist()
        copyTail.assertDoesNotExist()
    }

    @Test fun scaledOutputActionsStaySeparateInBothThemes() {
        val clipboard = TestClipboard()
        val night = mutableStateOf(false)
        val scale = mutableStateOf(DisplayScale())
        val item = StreamItem("c", "fileChange", "diff", "r", output = "  +ok\n")
        val state = ConversationState(items = mapOf(item.key to item))
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(night.value)) {
                    CodexUiTheme {
                        Box(Modifier.width(280.dp)) {
                            CompositionLocalProvider(
                                LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.6f),
                                LocalClipboardManager provides clipboard,
                            ) {
                                DisplayLayout(scale.value) { Conversation(state) }
                            }
                        }
                    }
                }
            }
        }
        val min = 48 * ui.activity.resources.displayMetrics.density - 1
        for (dark in listOf(false, true)) for (percent in listOf(80, 130)) {
            ui.runOnIdle {
                clipboard.value = null
                night.value = dark
                scale.value = DisplayScale().withControls(percent).withLocal(Element.OUTPUT, percent)
            }
            val strip = ui.onNodeWithTag("activityStrip")
            strip.performClick()
            val toggle = ui.onNodeWithText("查看输出")
            val copy = ui.onNodeWithContentDescription("复制输出")
            val left = toggle.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val right = copy.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(left.width >= min && left.height >= min && left.right <= right.left)
            assertTrue(right.width >= min && right.height >= min)
            toggle.performTouchInput { click() }
            ui.onNodeWithText(item.output).assertIsDisplayed()
            copy.performTouchInput { click() }
            assertEquals(item.output, ui.runOnIdle { clipboard.value?.text })
            ui.onNodeWithText("收起输出").performClick()
            ui.onNodeWithText(item.output).assertDoesNotExist()
            strip.performClick()
        }
    }

    @Test fun longCodeStreamCoalescesWhileReadingEarlierLines() {
        val parses = AtomicInteger()
        val nanos = AtomicLong()
        val measure: (String) -> List<ReplyBlock> = { source ->
            val start = System.nanoTime()
            parseReply(source).also {
                nanos.addAndGet(System.nanoTime() - start)
                parses.incrementAndGet()
            }
        }
        val sample = "```kt\n" + "  println(1)\n".repeat(90)
        val reply = mutableStateOf(StreamItem("a", "agentMessage", sample, "r"))
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    val item = reply.value
                    Conversation(ConversationState(threadId = "t", items = mapOf(item.key to item)), parse = measure)
                }
            }
        }
        waitFor(sample.removePrefix("```kt\n"))
        val list = ui.onNode(hasScrollToIndexAction())
        fun position() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        ui.onNodeWithTag("replyCode").performTouchInput { swipeDown(durationMillis = 600) }
        ui.waitForIdle()
        val before = position()
        assertTrue("Swipe did not leave the bottom", before > 0)
        val start = SystemClock.elapsedRealtime()
        val deltas = 120
        for (n in 1..deltas) {
            ui.runOnUiThread { reply.value = reply.value.copy(body = reply.value.body.append("  println($n)\n")) }
            if (n % 10 == 0) ui.mainClock.advanceTimeByFrame()
        }
        ui.runOnUiThread { reply.value = reply.value.copy(body = reply.value.body.append("```"), completed = true) }
        waitFor(reply.value.text.removePrefix("```kt\n").removeSuffix("```"))
        ui.waitForIdle()
        val elapsed = SystemClock.elapsedRealtime() - start
        assertTrue("Reading position reset", position() >= before)
        assertTrue("Not coalesced", parses.get() in 2 until deltas)
        Log.i("CodexUiMarkdown", "codeDeltas=$deltas parses=${parses.get()} parseUs=${nanos.get() / 1000} elapsedMs=$elapsed")
    }
}
