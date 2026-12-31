package dev.codexui

import android.content.pm.ApplicationInfo
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.withToolOutput
import dev.codexui.state.CodexReducer
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.ConversationViewport
import dev.codexui.ui.conversation.rememberConversationViewport
import dev.codexui.ui.conversation.outputRanges
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicLong

// In-process regression samples, not a release benchmark. Use real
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

    private fun toggle(name: String, round: Int) {
        val log = StreamItem.keyFor("t200", "log")
        val command = StreamItem.keyFor("t200", "cmd")
        val toolAction = name == "output" || name == "hide"
        val targetKey = if (toolAction) "tool:$log" else "strip:$command"
        val target = when (name) {
            "output" -> "output:0:$log"
            "hide", "close" -> targetKey
            else -> "tool:$command"
        }
        // Locate the same tool on both builds before starting the click clock.
        // An expanded strip may occupy more than the available viewport.
        if (ui.runOnIdle { viewport.scroll.layoutInfo.visibleItemsInfo.none { it.key == targetKey } }) {
            ui.onNode(hasScrollToIndexAction()).performScrollToKey(targetKey)
        }
        val node = when (name) {
            "output" -> ui.onNode(hasTestTag("toggle:$log") and hasText("查看输出"))
            "hide" -> ui.onNode(hasTestTag("toggle:$log") and hasText("收起输出"))
            else -> ui.onNode(hasTestTag("activityStrip") and hasText("命令 ×3", substring = true))
        }
        // Lazy items can redraw their own layer without redrawing a parent
        // modifier. Observe the window, and ignore frames with old geometry.
        val decor = ui.activity.window.decorView
        val committedUs = AtomicLong()
        val before = ui.runOnIdle { viewport.scroll.layoutInfo.totalItemsCount }
        val change = if (toolAction) outputRanges(state.value.items.getValue(log).output).size else 4
        val expected = if (name == "hide" || name == "close") before - change else before + change
        var preDraws = 0
        var matched = 0
        var started = 0L
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                preDraws++
                val layout = viewport.scroll.layoutInfo
                if (layout.totalItemsCount == expected && layout.visibleItemsInfo.any { it.key == target }) {
                    matched++
                    decor.viewTreeObserver.registerFrameCommitCallback {
                        committedUs.compareAndSet(0L, (System.nanoTime() - started) / 1000)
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
            // A layout can finish during the draw pass after pre-draw has
            // already run. Request one more traversal only if still waiting;
            // never count idleness or an unrelated frame as a commit.
            ui.runOnIdle { if (committedUs.get() == 0L) decor.invalidate() }
            ui.waitUntil(10_000) { committedUs.get() > 0 }
        } finally {
            ui.runOnUiThread {
                decor.viewTreeObserver.removeOnPreDrawListener(listener)
                if (committedUs.get() == 0L) {
                    val layout = viewport.scroll.layoutInfo
                    Log.e("CodexUiChat", "case=$name round=$round target=$target before=$before expected=$expected " +
                        "actual=${layout.totalItemsCount} preDraws=$preDraws matched=$matched " +
                        "visible=${layout.visibleItemsInfo.map { it.key }}")
                }
            }
        }
        val visible = ui.runOnIdle { viewport.scroll.layoutInfo.visibleItemsInfo }
        results += "case=$name round=$round actionToCommitUs=${committedUs.get()} " +
            "tools=${visible.count { it.contentType == "tool" }} blocks=${visible.count { it.contentType == "output" }}"
    }

    @Test fun expandedLogsAndLongChatFrameSamples() {
        val initial = state.value
        val fixture = mutableStateOf(1)
        ui.activityRule.scenario.onActivity { activity ->
            val display = requireNotNull(activity.window.decorView.display)
            val debug = activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            results += "build=${if (debug) "debug" else "performance"} hz=${display.refreshRate} rows=200 outputUnits=19992"
            activity.setContent {
                CodexUiTheme {
                    key(fixture.value) {
                        viewport = rememberConversationViewport(state.value)
                        Conversation(state.value, viewport = viewport)
                    }
                }
            }
        }
        // Round zero captures first exposure, not a process cold start.
        for (round in 0..3) {
            // Don't carry fling velocity, a partially scrolled lazy item or
            // a pending remeasure from the preceding gesture into a click.
            ui.runOnIdle {
                state.value = initial
                fixture.value = round
            }
            ui.runOnIdle {
                assertEquals(0, viewport.scroll.firstVisibleItemIndex)
                assertEquals(0, viewport.scroll.firstVisibleItemScrollOffset)
                assertTrue(viewport.expanded.isEmpty() && viewport.visibleOutputs.isEmpty())
            }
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
            viewport.expanded.clear()
            viewport.visibleOutputs.clear()
            // Leave the newest turn closed for "more"; open it for scrolling.
            for (n in 191 until 191 + count) {
                viewport.expanded[StreamItem.keyFor("t$n", "cmd")] = true
                viewport.visibleOutputs[StreamItem.keyFor("t$n", "log")] = true
            }
        }
        // Position after the new data set has been measured, not while a
        // previous fling or the previous output keys still own the anchor.
        ui.waitForIdle()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        ui.waitForIdle()
        assertEquals(0, ui.runOnIdle { viewport.scroll.firstVisibleItemIndex })
    }

    @Test fun openLogsKeepTheirAnchorAndRefreshAfterFolding() {
        val first = StreamItem("a", "commandExecution", "first", "t", output = "a".repeat(6000))
        val second = StreamItem("b", "fileChange", "second", "t", output = "b".repeat(3000))
        fun update(a: StreamItem, b: StreamItem) {
            state.value = ConversationState(threadId = "mock", items = listOf(a, b).associateBy { it.key })
        }
        update(first, second)
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    viewport = rememberConversationViewport(state.value)
                    Conversation(state.value, viewport = viewport)
                }
            }
        }
        val strip = ui.onNode(hasTestTag("activityStrip"))
        val list = ui.onNode(hasTestTag("conversation") and hasScrollToIndexAction())
        fun toggleStrip() = strip.performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
        toggleStrip()
        for (tool in listOf(first, second)) {
            list.performScrollToKey("tool:${tool.key}")
            ui.onNode(hasTestTag("toggle:${tool.key}")).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
        }
        val reading = "output:${384 * 6}:${first.key}"
        list.performScrollToKey(reading)
        fun anchor() = ui.runOnIdle {
            val scroll = viewport.scroll
            scroll.layoutInfo.visibleItemsInfo.first { it.index == scroll.firstVisibleItemIndex }.key to
                scroll.firstVisibleItemScrollOffset
        }
        val before = anchor()
        assertEquals(reading, before.first)
        ui.runOnIdle { update(first, second.withToolOutput("more\n".repeat(32), append = true)) }
        assertEquals(before, anchor())
        list.performScrollToKey("strip:${first.key}")
        toggleStrip()
        assertEquals(1, ui.runOnIdle { viewport.scroll.layoutInfo.totalItemsCount })
        val open = setOf(first.key, second.key)
        assertEquals(open, ui.runOnIdle { viewport.visibleOutputs.keys.toSet() })
        val corrected = first.withToolOutput("修正后的输出")
        ui.runOnIdle { update(corrected, second) }
        ui.waitForIdle()
        val correctedKey = "output:0:${first.key}"
        val neighborRanges = outputRanges(second.output)
        val neighbor = neighborRanges.last()
        val neighborKey = "output:${neighbor.first}:${second.key}"
        val expectedCount = 4 + neighborRanges.size
        toggleStrip()
        // Reopening should reveal the first tool and its corrected output
        // without a test-driven scroll. A matching count alone is insufficient.
        ui.waitUntil(5_000) {
            ui.runOnUiThread {
                val layout = viewport.scroll.layoutInfo
                layout.totalItemsCount == expectedCount && layout.visibleItemsInfo.any { it.key == correctedKey }
            }
        }
        val correctedNode = ui.onNode(hasTestTag(correctedKey) and hasText(corrected.output))
        correctedNode.assertIsDisplayed()
        // Exercise both key lookups after the new layout, including the
        // neighbor whose temporary "more" suffix was also replaced.
        list.performScrollToKey(neighborKey)
        ui.onNode(hasTestTag(neighborKey) and hasText(second.output.substring(neighbor))).assertIsDisplayed()
        list.performScrollToKey(correctedKey)
        correctedNode.assertIsDisplayed()
        assertEquals(expectedCount, ui.runOnIdle { viewport.scroll.layoutInfo.totalItemsCount })
        assertEquals(open, ui.runOnIdle { viewport.visibleOutputs.keys.toSet() })
    }

    @Test fun thousandRepliesWithThirtyStreamingLogs() {
        val log = "0123456789abcdef ".repeat(1100)
        val items = buildList {
            for (n in 1..1000) add(StreamItem("a", "agentMessage", "Reply $n", "t$n", completed = true))
            for (n in 1..30) add(StreamItem("log$n", "commandExecution", "test $n", "t1000", output = log))
        }
        state.value = ConversationState(threadId = "mock", turnId = "t1000", items = items.associateBy { it.key })
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    viewport = rememberConversationViewport(state.value)
                    Conversation(state.value, viewport = viewport)
                }
            }
        }
        val list = ui.onNode(hasScrollToIndexAction())
        ui.onNode(hasTestTag("activityStrip")).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
        val logs = items.takeLast(30)
        for (tool in logs) {
            list.performScrollToKey("tool:${tool.key}")
            val node = ui.onNode(hasTestTag("toggle:${tool.key}"))
            node.performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
            ui.waitForIdle()
        }
        val expanded = ui.runOnIdle { viewport.visibleOutputs.keys.toSet() }
        assertEquals(logs.map { it.key }.toSet(), expanded)
        val batches = logs.map { tool ->
            CodexAction.Notification(CodexEvent("item/commandExecution/outputDelta", buildJsonObject {
                put("threadId", "mock"); put("turnId", "t1000"); put("itemId", tool.id); put("delta", ".")
            }))
        }
        val first = "output:0:${logs.first().key}"
        list.performScrollToKey(first)
        val anchor = ui.runOnIdle { viewport.scroll.layoutInfo.visibleItemsInfo.first().key }
        for (tick in 1..20) {
            ui.runOnIdle { for (delta in batches) state.value = CodexReducer.reduce(state.value, delta) }
            if (tick == 1) assertEquals(anchor, ui.runOnIdle { viewport.scroll.layoutInfo.visibleItemsInfo.first().key })
            if (tick % 5 == 0) list.performTouchInput {
                if (tick % 10 == 0) swipeDown() else swipeUp()
            }
        }
        list.performScrollToKey(first)
        val layout = ui.runOnIdle { viewport.scroll.layoutInfo }
        val totalBlocks = outputRanges(log + ".".repeat(20)).size * 30
        assertEquals(1000 + 1 + 30 + totalBlocks, layout.totalItemsCount)
        assertTrue(layout.visibleItemsInfo.any { it.key == first })
        assertTrue(layout.visibleItemsInfo.size < 30)
        for (tool in logs) assertEquals(log + ".".repeat(20), state.value.items.getValue(tool.key).output)
        assertEquals(expanded, ui.runOnIdle { viewport.visibleOutputs.keys.toSet() })
        android.util.Log.i("CodexUiChat", "stressRows=1000 open=30 deltas=600 blocks=$totalBlocks visible=${layout.visibleItemsInfo.size}")
    }

    private fun scroll(round: Int, expanded: Boolean, streaming: Boolean) {
        val window = ui.activity.window
        // The fixture is a single full-size list. Dispatch on the owner thread:
        // looking up the semantics tree on every move can race a streaming layout.
        val content = ui.runOnIdle { requireNotNull(window.decorView.findViewById<View>(android.R.id.content)) }
        var downTime = 0L
        fun touch(action: Int, step: Int) = ui.runOnIdle {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) downTime = now
            val event = MotionEvent.obtain(downTime, now, action, content.width * 0.5f,
                content.height * (0.2f + step * 0.12f), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(content.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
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
                touch(MotionEvent.ACTION_DOWN, 0)
                for (step in (1..5) + (4 downTo 0)) {
                    if (streaming) ui.runOnUiThread {
                        repeat(30) { state.value = CodexReducer.reduce(state.value, delta) }
                    }
                    touch(MotionEvent.ACTION_MOVE, step)
                    if (step == 5) assertTrue(ui.runOnIdle { viewport.scroll.canScrollBackward })
                }
                touch(MotionEvent.ACTION_UP, 0)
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
