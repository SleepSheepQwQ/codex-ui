package dev.codexui

import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.ReplyBlock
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

@RunWith(AndroidJUnit4::class)
class MarkdownUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun waitFor(text: String) {
        ui.waitUntil(10_000) { ui.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1 }
    }

    @Test fun wideTableScrollsTogetherAndRawModePreservesTheSource() {
        val rendered = mutableStateOf(true)
        val source = "| 项目 | 方案一 | 方案二 | 方案三 |\n| --- | --- | --- | --- |\n" +
            "| **倒计时** | 60 秒 | 55 秒 | 50 秒 |"
        val item = StreamItem("a", "agentMessage", source, completed = true)
        val state = ConversationState(items = mapOf(item.key to item))
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    Box(Modifier.width(240.dp)) {
                        DisplayLayout(DisplayScale(renderMarkdown = rendered.value)) { Conversation(state) }
                    }
                }
            }
        }
        waitFor("倒计时")
        ui.onNodeWithText("项目").assertIsDisplayed()
        val table = ui.onNodeWithTag("replyTable")
        table.performTouchInput { swipeLeft() }
        assertTrue(table.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > 0)
        ui.onNodeWithText("方案三").assertIsDisplayed()
        ui.onNodeWithText("50 秒").assertIsDisplayed()
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnIdle { rendered.value = false }
            ui.mainClock.advanceTimeByFrame()
            table.assertDoesNotExist()
            ui.onNodeWithText(source).assertIsDisplayed()
            ui.onNodeWithContentDescription("复制原文").assertIsDisplayed()
            // The already parsed reply is cached. Switching back must not
            // leave the raw text around or require another animation frame.
            ui.runOnIdle { rendered.value = true }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithText(source).assertDoesNotExist()
            ui.onNodeWithText("倒计时").assertIsDisplayed()
            table.assertIsDisplayed()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun narrowMarkdownCopiesExactTextAndConfirmsLinksInBothThemes() {
        val night = mutableStateOf(false)
        val copied = object : ClipboardManager {
            var value: AnnotatedString? = null
            override fun getText() = value
            override fun setText(annotatedString: AnnotatedString) { value = annotatedString }
        }
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        val url = "https://example.org/confirmed"
        val code = "  val x = " + "long".repeat(40) + "\n\n"
        val source = "[文档]($url)\n\n```kt\n$code```"
        val items = listOf(
            StreamItem("u", "userMessage", "**用户原文**"),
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
                                DisplayLayout(DisplayScale().withControls(80).withLocal(Element.REPLY, 80)) {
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
            for ((label, expected) in listOf("复制原文" to source, "复制代码" to code)) {
                val button = ui.onNodeWithContentDescription(label)
                val bounds = button.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val min = 48 * ui.activity.resources.displayMetrics.density - 1
                assertTrue("$label too small: $bounds", bounds.width >= min && bounds.height >= min)
                button.performClick()
                assertEquals(expected, ui.runOnIdle { copied.value?.text })
            }
            val link = ui.onNodeWithText("文档")
            link.performTouchInput { click() }
            val confirm = ui.assertInstantWindow(ui.onNodeWithText(url))
            assertTrue(opened.isEmpty())
            ui.onNodeWithText("取消").performClick()
            ui.onNodeWithText(url).assertDoesNotExist()
            ui.assertWindowRemoved(confirm)
            assertTrue(opened.isEmpty())
        }
        ui.onNodeWithText("文档").performTouchInput { click() }
        ui.onNodeWithText("打开").performClick()
        ui.runOnIdle { assertEquals(listOf(url), opened) }
        val pane = ui.onNodeWithTag("replyCode")
        pane.performTouchInput { swipeLeft() }
        assertTrue(pane.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > 0)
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
            ui.runOnUiThread { reply.value = reply.value.copy(text = reply.value.text + "  println($n)\n") }
            if (n % 10 == 0) ui.mainClock.advanceTimeByFrame()
        }
        ui.runOnUiThread { reply.value = reply.value.copy(text = reply.value.text + "```", completed = true) }
        waitFor(reply.value.text.removePrefix("```kt\n").removeSuffix("```"))
        ui.waitForIdle()
        val elapsed = SystemClock.elapsedRealtime() - start
        assertTrue("Reading position reset", position() >= before)
        assertTrue("Not coalesced", parses.get() in 2 until deltas)
        Log.i("CodexUiMarkdown", "codeDeltas=$deltas parses=${parses.get()} parseUs=${nanos.get() / 1000} elapsedMs=$elapsed")
    }
}
