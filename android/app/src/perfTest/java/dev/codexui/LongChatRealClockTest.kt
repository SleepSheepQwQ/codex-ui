package dev.codexui

import android.content.pm.ApplicationInfo
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.codexui.domain.StreamItem
import dev.codexui.state.CodexReducer
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.conversation.ActivityExpansion
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.ConversationReadingState
import dev.codexui.ui.conversation.rememberConversationReadingState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// Deliberately no Compose test rule, test frame clock, runOnIdle or injected
// recomposer. The instrumentation thread waits while Choreographer drives UI.
@RunWith(AndroidJUnit4::class)
class LongChatRealClockTest {
    @get:Rule val activity = ActivityScenarioRule(MainActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val logs = LongChatWorkload.logs
    private val batches = LongChatWorkload.batches

    private class DrawTicket(val revision: Int, val index: Int, val key: String) {
        val ready = CountDownLatch(1)
        var end = 0L

        fun await() = check(ready.await(10, TimeUnit.SECONDS)) {
            "No matching content draw: revision=$revision index=$index key=$key"
        }
    }

    @Test fun streamingWithRealFrames() {
        lateinit var window: Window
        var hz = 0f
        activity.scenario.onActivity {
            check(it.packageName == "dev.codexui.preview.perf")
            check((it.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0)
            window = it.window
            check(window.decorView.isHardwareAccelerated)
            hz = requireNotNull(window.decorView.display).refreshRate
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("real-clock.txt").bufferedWriter().use { out ->
            out.appendLine("build=performance clock=choreographer hz=$hz rows=1000 logs=30 deltas=600")
            for (pair in 1..4) for (viewport in listOf(pair % 2 == 0, pair % 2 != 0)) {
                val layout = if (viewport) "viewport" else "inline"
                out.appendLine("pair=$pair layout=$layout mode=review ${measure(window, viewport)}")
                out.flush()
            }
        }
    }

    private fun measure(window: Window, viewport: Boolean): String {
        val state = mutableStateOf(LongChatWorkload.initial)
        val revision = mutableStateOf(0)
        lateinit var reading: ConversationReadingState
        var ticket = DrawTicket(0, 0, StreamItem.keyFor("t1000", "a"))
        activity.scenario.onActivity {
            it.setContent {
                key(state) {
                    CodexUiTheme {
                        reading = rememberConversationReadingState(state.value)
                        val drawnRevision = revision.value
                        Box(Modifier.fillMaxSize().drawWithContent {
                            drawContent()
                            val pending = ticket
                            if (pending.end == 0L && pending.revision == drawnRevision) {
                                val list = reading.scroll
                                val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { item -> item.index == pending.index }
                                if (list.firstVisibleItemIndex == pending.index &&
                                    list.firstVisibleItemScrollOffset == 0 && anchor?.key == pending.key
                                ) {
                                    // CPU content-draw completion, not presentation or
                                    // input-event latency. Inspect no text in this span.
                                    pending.end = System.nanoTime()
                                    pending.ready.countDown()
                                }
                            }
                        }) {
                            if (viewport) ViewportConversation(state.value, reading)
                            else Conversation(state.value, reading = reading)
                        }
                    }
                }
            }
        }
        ticket.await()
        val bottomKey = if (viewport) logs.last().key else StreamItem.keyFor("t1000", "a")
        instrumentation.runOnMainSync {
            ticket = DrawTicket(1, 0, bottomKey)
            reading.expanded[logs.first().key] = ActivityExpansion.All
            logs.forEach { reading.visibleOutputs[it.key] = true }
            reading.scroll.requestScrollToItem(0)
            revision.value = 1
        }
        ticket.await()

        val starts = LongArray(batches.size)
        val updateStarts = LongArray(batches.size)
        val updates = LongArray(batches.size)
        val drawEnds = LongArray(batches.size)
        val anchors = IntArray(batches.size)
        val frames = mutableListOf<FrameMetrics>()
        val drained = CountDownLatch(1)
        var dropped = 0
        var maxHeap = 0L
        val runtime = Runtime.getRuntime()
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, missed ->
            if (drained.count == 0L) return@OnFrameMetricsAvailableListener
            dropped += missed
            val input = frame.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) +
                frame.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION)
            if (drawEnds.last() != 0L && input >= drawEnds.last()) drained.countDown()
            else if (starts.first() != 0L && input >= starts.first() &&
                frame.getMetric(FrameMetrics.TOTAL_DURATION) > 0 &&
                frame.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L
            ) frames.add(FrameMetrics(frame))
        }
        instrumentation.runOnMainSync {
            window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
        }
        val before = Debug.getRuntimeStats()
        val after: Map<String, String>
        try {
            for ((index, batch) in batches.withIndex()) {
                val expectedIndex = if (index in 8..11) (if (viewport) 530 else 500) else 0
                val expectedKey = if (expectedIndex == 0) bottomKey else StreamItem.keyFor("t500", "a")
                instrumentation.runOnMainSync {
                    ticket = DrawTicket(index + 2, expectedIndex, expectedKey)
                    starts[index] = System.nanoTime()
                    if (index == 8) reading.scroll.requestScrollToItem(expectedIndex)
                    if (index == 12) reading.scroll.requestScrollToItem(0)
                    updateStarts[index] = System.nanoTime()
                    for (delta in batch) state.value = CodexReducer.reduce(state.value, delta)
                    updates[index] = System.nanoTime() - updateStarts[index]
                    revision.value = index + 2
                }
                ticket.await()
                // Verification and heap sampling are outside request-to-draw.
                instrumentation.runOnMainSync {
                    drawEnds[index] = ticket.end
                    maxHeap = maxOf(maxHeap, runtime.totalMemory() - runtime.freeMemory())
                    anchors[index] = reading.scroll.firstVisibleItemIndex
                    assertEquals(expectedIndex, anchors[index])
                    assertEquals(0, reading.scroll.firstVisibleItemScrollOffset)
                    val events = state.value.events
                    assertEquals(minOf(500, (index + 1) * logs.size), events.size)
                    assertEquals(batch.map { it.event }, events.takeLast(batch.size))
                    assertEquals(mapOf(logs.first().key to ActivityExpansion.All), reading.expanded.toMap())
                    assertEquals(logs.map { it.key }.toSet(), reading.visibleOutputs.filterValues { it }.keys)
                }
            }
            after = Debug.getRuntimeStats()
            // Ensure one later report has arrived before removing the listener.
            // No sleeps and no fake frame advancement; the main loop stays free.
            instrumentation.runOnMainSync { window.decorView.postInvalidateOnAnimation() }
            check(drained.await(10, TimeUnit.SECONDS)) { "Frame reports did not drain" }
        } finally {
            instrumentation.runOnMainSync { window.removeOnFrameMetricsAvailableListener(listener) }
        }
        assertEquals(LongChatWorkload.expected, state.value.items.values.toList())
        assertEquals(batches.flatten().takeLast(500).map { it.event }, state.value.events)
        fun change(name: String) = after.getValue(name).toLong() - before.getValue(name).toLong()
        val origin = starts.first()
        fun offsets(times: LongArray) = times.joinToString(",") { (it - origin).toString() }
        fun samples(metric: Int, base: Long = 0L) =
            frames.joinToString(",") { (it.getMetric(metric) - base).toString() }
        return "allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")} " +
            "maxSampledHeapBytes=$maxHeap droppedReports=$dropped anchors=${anchors.joinToString(",")} " +
            "batchStartNs=${offsets(starts)} updateStartNs=${offsets(updateStarts)} " +
            "updateNs=${updates.joinToString(",")} drawEndNs=${offsets(drawEnds)} " +
            "intendedNs=${samples(FrameMetrics.INTENDED_VSYNC_TIMESTAMP, origin)} " +
            "frameNs=${samples(FrameMetrics.TOTAL_DURATION)} waitNs=${samples(FrameMetrics.UNKNOWN_DELAY_DURATION)} " +
            "layoutNs=${samples(FrameMetrics.LAYOUT_MEASURE_DURATION)} drawNs=${samples(FrameMetrics.DRAW_DURATION)}"
    }
}
