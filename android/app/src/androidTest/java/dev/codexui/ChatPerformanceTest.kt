package dev.codexui

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.state.CodexReducer
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.ConversationViewport
import dev.codexui.ui.conversation.rememberConversationViewport
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicLong

// In-process Debug regression samples, not a release benchmark. Use real
// Window frames, not the Compose test clock, for elapsed times.
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ChatPerformanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var viewport: ConversationViewport
    private val state = mutableStateOf(sample())
    private val results = mutableListOf<String>()

    private fun sample(): ConversationState {
        val log = "0123456789abcdef ".repeat(1176) // 19,992 UTF-16 units
        val items = buildList {
            for (n in 1..200) {
                val turn = "t$n"
                add(StreamItem("cmd", "commandExecution", "build $n", turn, true, "completed"))
                add(StreamItem("file", "fileChange", "Sample$n.kt", turn, true, "completed"))
                if (n == 200) add(StreamItem("extra", "commandExecution", "check", turn, true, "completed"))
                add(StreamItem("log", "commandExecution", "test $n", turn, true, "completed", output = log))
                val body = if (n % 3 == 0) "Explanation $n. ".repeat(24) + "\n\n```kt\nprintln($n)\n```"
                    else "Reply $n"
                add(StreamItem("a", "agentMessage", body, turn, completed = n != 200))
            }
        }
        return ConversationState(threadId = "mock", turnId = "t200", items = items.associateBy { it.key })
    }

    private fun height() = viewport.scroll.layoutInfo.visibleItemsInfo.first { it.index == 0 }.size

    private fun toggle(name: String, round: Int) {
        val node = when (name) {
            "output" -> ui.onNodeWithText("查看输出")
            "hide" -> ui.onNodeWithText("收起输出")
            else -> ui.onNode(hasTestTag("activityStrip") and hasText("命令 ×3", substring = true))
        }
        // Lazy items can redraw their own layer without redrawing a parent
        // modifier. Observe the window, and ignore frames with old geometry.
        val decor = ui.activity.window.decorView
        val committedUs = AtomicLong()
        val oldHeight = ui.runOnIdle { height() }
        var started = 0L
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (height() != oldHeight) {
                    decor.viewTreeObserver.removeOnPreDrawListener(this)
                    decor.viewTreeObserver.registerFrameCommitCallback {
                        committedUs.set((System.nanoTime() - started) / 1000)
                    }
                }
                return true
            }
        }
        try {
            node.performSemanticsAction(SemanticsActions.OnClick) { click ->
                check(decor.isHardwareAccelerated)
                decor.viewTreeObserver.addOnPreDrawListener(listener)
                started = System.nanoTime()
                check(click())
            }
            ui.waitUntil(10_000) { committedUs.get() > 0 }
        } finally {
            ui.runOnUiThread { decor.viewTreeObserver.removeOnPreDrawListener(listener) }
        }
        results += "case=$name round=$round actionToCommitUs=${committedUs.get()}"
    }

    @Test fun expandedLogsAndLongChatFrameSamples() {
        val initial = state.value
        ui.activityRule.scenario.onActivity { activity ->
            val display = requireNotNull(activity.window.decorView.display)
            results += "build=debug hz=${display.refreshRate} rows=200 outputUnits=19992"
            activity.setContent {
                CodexUiTheme {
                    viewport = rememberConversationViewport(state.value)
                    Conversation(state.value, viewport = viewport)
                }
            }
        }
        for (round in 1..3) {
            reset(initial, 0)
            toggle("open", round)
            toggle("output", round)
            toggle("hide", round)
            toggle("close", round)
            reset(initial, 9)
            toggle("more", round)
            assertEquals(10, ui.runOnIdle { viewport.expanded.size })
            for (expanded in listOf(false, true)) for (streaming in listOf(false, true)) {
                reset(initial, if (expanded) 10 else 0)
                scroll(round, expanded, streaming)
            }
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("chat-frames.txt").bufferedWriter().use {
            for (line in results) it.appendLine(line)
        }
    }

    private fun reset(initial: ConversationState, count: Int) {
        ui.runOnIdle {
            state.value = initial
            viewport.scroll.requestScrollToItem(0)
            viewport.expanded.clear()
            viewport.visibleOutputs.clear()
            // Leave the newest turn closed for "more"; open it for scrolling.
            for (n in 191 until 191 + count) {
                viewport.expanded[StreamItem.keyFor("t$n", "cmd")] = true
                viewport.visibleOutputs[StreamItem.keyFor("t$n", "log")] = true
            }
        }
        ui.waitForIdle()
    }

    private fun scroll(round: Int, expanded: Boolean, streaming: Boolean) {
        val list = ui.onNode(hasScrollToIndexAction())
        val window = ui.activity.window
        val frames = mutableListOf<Long>()
        var dropped = 0
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, missed ->
            dropped += missed
            val duration = frame.getMetric(FrameMetrics.TOTAL_DURATION)
            if (duration > 0 && frame.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) frames.add(duration)
        }
        val key = StreamItem.keyFor("t200", "a")
        val before = state.value.items.getValue(key).text
        val delta = CodexAction.Notification(CodexEvent("item/agentMessage/delta", buildJsonObject {
            put("threadId", "mock"); put("turnId", "t200"); put("itemId", "a"); put("delta", ".")
        }))
        val stats = Debug.getRuntimeStats()
        ui.runOnIdle { window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
        try {
            // Reverse direction without lifting. Split the gesture so real
            // reducer updates happen while a pointer is still down.
            repeat(2) {
                list.performTouchInput { down(Offset(center.x, bottom * 0.2f)) }
                for (step in (1..5) + (4 downTo 0)) {
                    if (streaming) ui.runOnUiThread {
                        repeat(30) { state.value = CodexReducer.reduce(state.value, delta) }
                    }
                    list.performTouchInput { moveTo(Offset(center.x, bottom * (0.2f + step * 0.12f)), 24L) }
                    if (step == 5) assertTrue(ui.runOnIdle { viewport.scroll.canScrollBackward })
                }
                list.performTouchInput { up() }
            }
            ui.waitForIdle()
            ui.waitUntil(5_000) { ui.runOnUiThread { frames.size >= 3 } }
        } finally {
            ui.runOnIdle { window.removeOnFrameMetricsAvailableListener(listener) }
        }
        val end = Debug.getRuntimeStats()
        fun change(name: String) = end.getValue(name).toLong() - stats.getValue(name).toLong()
        val sorted = ui.runOnIdle { frames.sorted() }
        fun percentile(p: Int) = sorted[(sorted.size * p - 1) / 100] / 1000
        val deltas = if (streaming) 600 else 0
        assertEquals(before + ".".repeat(deltas), state.value.items.getValue(key).text)
        assertEquals(if (expanded) 10 else 0, ui.runOnIdle { viewport.visibleOutputs.size })
        results += "case=scroll round=$round open=${if (expanded) 10 else 0} deltas=$deltas " +
            "frames=${sorted.size} p95Us=${percentile(95)} p99Us=${percentile(99)} " +
            "over100ms=${sorted.count { it > 100_000_000L }} droppedReports=$dropped " +
            "allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")}"
    }
}
