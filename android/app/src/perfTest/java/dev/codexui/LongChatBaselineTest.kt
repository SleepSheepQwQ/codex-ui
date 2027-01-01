package dev.codexui

import android.content.pm.ApplicationInfo
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.state.CodexReducer
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.conversation.ActivityExpansion
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.ConversationReadingState
import dev.codexui.ui.conversation.rememberConversationReadingState
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LongChatBaselineTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private data class Replay(
        val label: String,
        val review: Boolean,
        val viewport: Boolean = false,
        val trace: MainThreadTrace? = null,
    )

    private val logs = (1..30).map {
        StreamItem("log$it", "commandExecution", "task $it", "t1000",
            output = "task-$it\n" + "0123456789abcdef".repeat(64))
    }
    private val initial = ConversationState(threadId = "mock", turnId = "t1000", items = buildList {
        for (i in 1..1000) add(StreamItem("a", "agentMessage", "Reply $i", "t$i", completed = true))
        addAll(logs)
    }.associateBy { it.key })
    private val state = mutableStateOf(initial)
    private lateinit var reading: ConversationReadingState
    private val batches = (1..20).map { step ->
        logs.map { tool ->
            CodexAction.Notification(CodexEvent("item/commandExecution/outputDelta", buildJsonObject {
                put("threadId", "mock")
                put("turnId", tool.turnId)
                put("itemId", tool.id)
                put("delta", "|$step:${tool.id}")
            }))
        }
    }

    @Test fun streamingWithOpenLogs() {
        val run = mutableStateOf(Replay("initial", false))
        val window = ui.activity.window
        val hz = ui.runOnIdle {
            val app = ui.activity.applicationInfo
            check(app.packageName == "dev.codexui.preview.perf")
            check((app.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0)
            check(window.decorView.isHardwareAccelerated)
            requireNotNull(window.decorView.display).refreshRate
        }
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexUiTheme {
                    key(run.value) {
                        reading = rememberConversationReadingState(state.value)
                        if (run.value.viewport) ViewportConversation(state.value, reading)
                        else Conversation(state.value, reading = reading)
                    }
                }
            }
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("long-chat.txt").bufferedWriter().use { out ->
            out.appendLine("build=performance hz=$hz rows=1000 logs=${logs.size} deltas=${batches.sumOf { it.size }}")
            val schedule = buildList {
                for (n in 1..3) {
                    add(Replay("round=$n", false))
                    add(Replay("round=$n", true))
                }
                // Balance first/second position within pairs. Never compare
                // against a different build, the tail runs or a traced replay.
                for (n in 1..4) {
                    for (viewport in listOf(n % 2 == 0, n % 2 != 0)) {
                        val layout = if (viewport) "viewport" else "inline"
                        add(Replay("pair=$n layout=$layout", true, viewport))
                    }
                }
                for (n in 1..3) add(Replay("trace=$n", true, trace = MainThreadTrace()))
            }
            for (replay in schedule) {
                val mode = if (replay.review) "review" else "tail"
                ui.runOnIdle {
                    run.value = replay
                    state.value = initial
                }
                ui.runOnIdle {
                    reading.expanded[logs.first().key] = ActivityExpansion.All
                    logs.forEach { reading.visibleOutputs[it.key] = true }
                }
                // New lazy items precede the reply in reverse-list order.
                if (replay.viewport) ui.runOnIdle { reading.scroll.requestScrollToItem(0) }
                ui.onNodeWithText(logs.last().output).assertIsDisplayed()
                if (replay.viewport) ui.onNodeWithText(logs.first().output).assertDoesNotExist()
                val metrics = measure(window, replay)
                val expected = initial.items.values.map { item ->
                    if (item.type != "commandExecution") item
                    else item.copy(output = item.output + (1..20).joinToString("") { "|$it:${item.id}" })
                }
                // Check all rows in order, not just the last visible suffix.
                assertEquals(expected, state.value.items.values.toList())
                assertEquals(batches.flatten().takeLast(500).map { it.event }, state.value.events)
                ui.runOnIdle {
                    assertEquals(if (replay.viewport) 1000 + logs.size else 1000, reading.scroll.layoutInfo.totalItemsCount)
                    assertEquals(mapOf(logs.first().key to ActivityExpansion.All), reading.expanded.toMap())
                    assertEquals(logs.map { it.key }.toSet(), reading.visibleOutputs.filterValues { it }.keys)
                }
                ui.onNodeWithText(expected.last().output).assertIsDisplayed()
                out.appendLine("${replay.label} mode=$mode $metrics")
                replay.trace?.writeTo(out)
            }
            checkViewportOutputs(run)
        }
    }

    // Outside all timing windows: materialize every tool, not just the last
    // visible suffix. Also re-read an equal-length correction made while folded.
    private fun checkViewportOutputs(run: MutableState<Replay>) {
        ui.runOnIdle { run.value = Replay("audit", true, viewport = true) }
        ui.runOnIdle {
            reading.expanded[logs.first().key] = ActivityExpansion.All
            logs.forEach { reading.visibleOutputs[it.key] = true }
        }
        for ((index, tool) in logs.asReversed().withIndex()) {
            ui.runOnIdle { reading.scroll.requestScrollToItem(index) }
            val output = tool.output + (1..20).joinToString("") { "|$it:${tool.id}" }
            ui.onNodeWithText(output).assertIsDisplayed()
            ui.runOnIdle {
                val list = reading.scroll
                assertEquals(index, list.firstVisibleItemIndex)
                assertEquals(tool.key, list.layoutInfo.visibleItemsInfo.first { it.index == index }.key)
            }
        }
        val id = logs.first().key
        val tool = ui.runOnIdle { state.value.items.getValue(id) }
        val fixed = tool.copy(output = tool.output.replaceFirst("\n0", "0\n"))
        check(fixed.output != tool.output && fixed.output.length == tool.output.length)
        ui.runOnIdle { reading.visibleOutputs.remove(id) }
        ui.onNodeWithText(tool.output).assertDoesNotExist()
        ui.runOnIdle { state.value = state.value.copy(items = state.value.items + (id to fixed)) }
        ui.onNodeWithText(fixed.output).assertDoesNotExist()
        ui.runOnIdle { reading.visibleOutputs[id] = true }
        ui.onNodeWithText(fixed.output).assertIsDisplayed()
        ui.onNodeWithText(tool.output).assertDoesNotExist()
    }

    private fun measure(window: Window, replay: Replay): String {
        val trace = replay.trace
        val review = replay.review
        val reviewIndex = if (replay.viewport) 500 + logs.size else 500
        val batchStarts = LongArray(batches.size)
        val updateStarts = LongArray(batches.size)
        val updates = LongArray(batches.size)
        val idle = LongArray(batches.size)
        val anchors = IntArray(batches.size)
        val frames = mutableListOf<FrameMetrics>()
        var dropped = 0
        var drained = false
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, missed ->
            if (drained) return@OnFrameMetricsAvailableListener
            dropped += missed
            // API 34: UNKNOWN_DELAY runs from intended vsync to input handling.
            // Bound the sample by that UI timestamp, not the asynchronous callback.
            val input = frame.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) +
                frame.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION)
            val ns = frame.getMetric(FrameMetrics.TOTAL_DURATION)
            if (idle.last() != 0L && input >= idle.last()) {
                drained = true
            } else if (batchStarts[0] != 0L && input >= batchStarts[0] &&
                ns > 0 && frame.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L
            ) {
                // The callback reuses its object. Keep all stages aligned by frame.
                frames.add(FrameMetrics(frame))
            }
        }
        val runtime = Runtime.getRuntime()
        var maxHeap = 0L
        ui.runOnIdle { window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
        val start = Debug.getRuntimeStats()
        val end: Map<String, String>
        try {
            for ((index, batch) in batches.withIndex()) {
                // Bracket the return (batch 13) without starting a worker in
                // the UI callback or waiting for one on the main thread.
                if (index == 11) trace?.start(batchStarts.first())
                ui.runOnIdle {
                    batchStarts[index] = System.nanoTime()
                    if (review && index == 8) reading.scroll.requestScrollToItem(reviewIndex)
                    if (review && index == 12) reading.scroll.requestScrollToItem(0)
                    // Wall time inside the main-thread callback, excluding the test
                    // clock, scroll requests and waiting for recomposition/draw.
                    val started = System.nanoTime()
                    for (delta in batch) state.value = CodexReducer.reduce(state.value, delta)
                    updates[index] = System.nanoTime() - started
                    updateStarts[index] = started
                }
                ui.runOnIdle {
                    idle[index] = System.nanoTime()
                    maxHeap = maxOf(maxHeap, runtime.totalMemory() - runtime.freeMemory())
                    // Verify every event before it can roll out of the 500-slot history.
                    val events = state.value.events
                    assertEquals(minOf(500, (index + 1) * logs.size), events.size)
                    for (i in batch.indices) assertEquals(batch[i].event, events[events.size - batch.size + i])
                    val expectedIndex = if (review && index in 8..11) reviewIndex else 0
                    val scroll = reading.scroll
                    anchors[index] = scroll.firstVisibleItemIndex
                    assertEquals(expectedIndex, anchors[index])
                    assertEquals(0, scroll.firstVisibleItemScrollOffset)
                    val anchor = scroll.layoutInfo.visibleItemsInfo.first { it.index == expectedIndex }
                    val expectedKey = when {
                        expectedIndex != 0 -> StreamItem.keyFor("t500", "a")
                        replay.viewport -> logs.last().key
                        else -> StreamItem.keyFor("t1000", "a")
                    }
                    assertEquals(expectedKey, anchor.key)
                    assertEquals(ActivityExpansion.All, reading.expanded[logs.first().key])
                    assertEquals(30, reading.visibleOutputs.count { it.value })
                }
                if (index == 13) trace?.stop()
            }
            end = Debug.getRuntimeStats()
            // Some reports arrive only after another draw. Keep drain frames and
            // allocations outside the sample, even when the renderer is queued.
            ui.waitUntil(5_000) {
                ui.runOnUiThread {
                    if (!drained) window.decorView.postInvalidateOnAnimation()
                    drained
                }
            }
        } finally {
            trace?.stop()
            ui.runOnIdle { window.removeOnFrameMetricsAvailableListener(listener) }
        }
        fun change(name: String) = end.getValue(name).toLong() - start.getValue(name).toLong()
        return ui.runOnUiThread {
            val origin = batchStarts.first()
            fun offsets(times: LongArray) = times.joinToString(",") { (it - origin).toString() }
            fun samples(metric: Int, base: Long = 0L) =
                frames.joinToString(",") { (it.getMetric(metric) - base).toString() }
            "allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")} " +
                "maxSampledHeapBytes=$maxHeap droppedReports=$dropped anchors=${anchors.joinToString(",")} " +
                "batchStartNs=${offsets(batchStarts)} updateStartNs=${offsets(updateStarts)} " +
                "updateNs=${updates.joinToString(",")} idleNs=${offsets(idle)} " +
                "intendedNs=${samples(FrameMetrics.INTENDED_VSYNC_TIMESTAMP, origin)} " +
                "frameNs=${samples(FrameMetrics.TOTAL_DURATION)} waitNs=${samples(FrameMetrics.UNKNOWN_DELAY_DURATION)} " +
                "layoutNs=${samples(FrameMetrics.LAYOUT_MEASURE_DURATION)} drawNs=${samples(FrameMetrics.DRAW_DURATION)}"
        }
    }
}
