package dev.codexui

import android.content.pm.ApplicationInfo
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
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
        val round = mutableStateOf(0)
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
                    key(round.value) {
                        reading = rememberConversationReadingState(state.value)
                        Conversation(state.value, reading = reading)
                    }
                }
            }
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("long-chat.txt").bufferedWriter().use { out ->
            out.appendLine("build=performance hz=$hz rows=1000 logs=${logs.size} deltas=${batches.sumOf { it.size }}")
            for (n in 1..3) {
                ui.runOnIdle {
                    round.value = n
                    state.value = initial
                }
                ui.runOnIdle {
                    reading.expanded[logs.first().key] = ActivityExpansion.All
                    logs.forEach { reading.visibleOutputs[it.key] = true }
                }
                ui.onNodeWithText(logs.last().output).assertIsDisplayed()
                val metrics = measure(window)
                val expected = initial.items.values.map { item ->
                    if (item.type != "commandExecution") item
                    else item.copy(output = item.output + (1..20).joinToString("") { "|$it:${item.id}" })
                }
                // Check all rows in order, not just the last visible suffix.
                assertEquals(expected, state.value.items.values.toList())
                assertEquals(batches.flatten().takeLast(500).map { it.event }, state.value.events)
                ui.runOnIdle {
                    assertEquals(1000, reading.scroll.layoutInfo.totalItemsCount)
                    assertEquals(mapOf(logs.first().key to ActivityExpansion.All), reading.expanded.toMap())
                    assertEquals(logs.map { it.key }.toSet(), reading.visibleOutputs.filterValues { it }.keys)
                }
                ui.onNodeWithText(expected.last().output).assertIsDisplayed()
                out.appendLine("round=$n $metrics")
            }
        }
    }

    private fun measure(window: Window): String {
        val updates = LongArray(batches.size)
        val frames = mutableListOf<FrameMetrics>()
        var dropped = 0
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, missed ->
            dropped += missed
            val ns = frame.getMetric(FrameMetrics.TOTAL_DURATION)
            if (ns > 0 && frame.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) {
                // The callback reuses its object. Keep all stages aligned by frame.
                frames.add(FrameMetrics(frame))
            }
        }
        val runtime = Runtime.getRuntime()
        var maxHeap = 0L
        val start = Debug.getRuntimeStats()
        ui.runOnIdle { window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
        try {
            for ((index, batch) in batches.withIndex()) {
                ui.runOnIdle {
                    // Leave the tail for four batches. Updates must not steal the reading position.
                    if (index == 8) reading.scroll.requestScrollToItem(500)
                    if (index == 12) reading.scroll.requestScrollToItem(0)
                    // Wall time inside the main-thread callback, excluding the test
                    // clock, scroll requests and waiting for recomposition/draw.
                    val started = System.nanoTime()
                    for (delta in batch) state.value = CodexReducer.reduce(state.value, delta)
                    updates[index] = System.nanoTime() - started
                }
                ui.runOnIdle {
                    maxHeap = maxOf(maxHeap, runtime.totalMemory() - runtime.freeMemory())
                    // Verify every event before it can roll out of the 500-slot history.
                    val events = state.value.events
                    assertEquals(minOf(500, (index + 1) * logs.size), events.size)
                    for (i in batch.indices) assertEquals(batch[i].event, events[events.size - batch.size + i])
                    val expectedIndex = if (index in 8..11) 500 else 0
                    val scroll = reading.scroll
                    assertEquals(expectedIndex, scroll.firstVisibleItemIndex)
                    assertEquals(0, scroll.firstVisibleItemScrollOffset)
                    val anchor = scroll.layoutInfo.visibleItemsInfo.first { it.index == expectedIndex }
                    assertEquals(StreamItem.keyFor("t${1000 - expectedIndex}", "a"), anchor.key)
                    assertEquals(ActivityExpansion.All, reading.expanded[logs.first().key])
                    assertEquals(30, reading.visibleOutputs.count { it.value })
                }
            }
            ui.waitUntil(5_000) { ui.runOnUiThread { frames.size >= 3 } }
        } finally {
            ui.runOnIdle { window.removeOnFrameMetricsAvailableListener(listener) }
        }
        val end = Debug.getRuntimeStats()
        fun change(name: String) = end.getValue(name).toLong() - start.getValue(name).toLong()
        return ui.runOnUiThread {
            fun samples(metric: Int) = frames.joinToString(",") { it.getMetric(metric).toString() }
            "allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")} " +
                "maxSampledHeapBytes=$maxHeap droppedReports=$dropped updateNs=${updates.joinToString(",")} " +
                "frameNs=${samples(FrameMetrics.TOTAL_DURATION)} waitNs=${samples(FrameMetrics.UNKNOWN_DELAY_DURATION)} " +
                "layoutNs=${samples(FrameMetrics.LAYOUT_MEASURE_DURATION)} drawNs=${samples(FrameMetrics.DRAW_DURATION)}"
        }
    }
}
