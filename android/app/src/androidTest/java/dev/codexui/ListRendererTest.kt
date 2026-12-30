package dev.codexui

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.io.PlatformTestStorageRegistry
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

// Only the list primitives: no network, Markdown, selection, menus or fake
// continuous invalidations. Same content, viewport, motion and update schedule.
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 31)
class ListRendererTest {
    private class Holder(val label: TextView) : RecyclerView.ViewHolder(label)

    @Test fun plainTextScroll() {
        val results = mutableListOf<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (round in 0..3) {
                val order = if (round % 2 == 0) listOf("compose", "recycler") else listOf("recycler", "compose")
                for (stream in listOf(false, true)) for (renderer in order) {
                    results += measure(scenario, renderer, round, stream)
                }
            }
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("renderers.txt").bufferedWriter().use {
            for (line in results) it.appendLine(line)
        }
    }

    private fun measure(scenario: ActivityScenario<MainActivity>, renderer: String, round: Int, stream: Boolean): String {
        val rows = Array(200) { "消息 $it · Reply" }
        lateinit var move: (Int) -> Unit
        lateinit var update: (Int) -> Unit
        lateinit var position: () -> Int
        var stepPx = 0
        scenario.onActivity { activity ->
            val rowHeight = (64 * activity.resources.displayMetrics.density).roundToInt()
            stepPx = rowHeight / 2
            if (renderer == "compose") {
                val text = rows.map { mutableStateOf(it) }
                val scroll = LazyListState()
                activity.setContentView(ComposeView(activity).apply {
                    setContent {
                        LazyColumn(Modifier.fillMaxSize(), state = scroll) {
                            items(rows.size, key = { it }) { index ->
                                BasicText(text[index].value, Modifier.fillMaxWidth().height(64.dp),
                                    style = TextStyle(fontSize = 16.sp), maxLines = 1)
                            }
                        }
                    }
                })
                move = { scroll.dispatchRawDelta(it.toFloat()) }
                position = { scroll.firstVisibleItemIndex }
                update = { text[it].value = rows[it] }
            } else {
                val manager = LinearLayoutManager(activity)
                val list = RecyclerView(activity).apply {
                    layoutManager = manager
                    itemAnimator = null
                    adapter = object : RecyclerView.Adapter<Holder>() {
                        init { setHasStableIds(true) }
                        override fun getItemCount() = rows.size
                        override fun getItemId(position: Int) = position.toLong()
                        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                            Holder(TextView(parent.context).apply {
                                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight)
                                gravity = Gravity.TOP or Gravity.START
                                textSize = 16f
                                maxLines = 1
                            })
                        override fun onBindViewHolder(holder: Holder, position: Int) {
                            holder.label.text = rows[position]
                        }
                    }
                }
                activity.setContentView(list)
                move = { list.scrollBy(0, it) }
                position = { manager.findFirstVisibleItemPosition() }
                update = { list.adapter!!.notifyItemChanged(it) }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        val frames = mutableListOf<Long>()
        var missed = 0
        var dropped = 0
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, lost ->
            dropped += lost
            val ns = frame.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = frame.getMetric(FrameMetrics.DEADLINE)
            if (ns > 0 && deadline > 0 && frame.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) {
                frames.add(ns)
                if (ns > deadline) missed++
            }
        }
        val done = CountDownLatch(1)
        var farthest = 0
        var start = 0L
        var elapsedUs = 0L
        val driver = object : Choreographer.FrameCallback {
            var step = 0
            override fun doFrame(time: Long) {
                if (step == 0) start = time
                if (step == 120) {
                    elapsedUs = (time - start) / 1000
                    done.countDown()
                    return
                }
                if (stream) {
                    val row = position() + 2
                    repeat(5) { rows[row] += "." }
                    update(row)
                }
                move(if (step < 60) stepPx else -stepPx)
                farthest = maxOf(farthest, position())
                step++
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        val before = Debug.getRuntimeStats()
        scenario.onActivity {
            check(position() == 0)
            it.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
            Choreographer.getInstance().postFrameCallback(driver)
        }
        try {
            check(done.await(30, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
        } finally {
            scenario.onActivity {
                Choreographer.getInstance().removeFrameCallback(driver)
                it.window.removeOnFrameMetricsAvailableListener(listener)
                check(farthest in 29..30 && position() == 0) { "$renderer: farthest=$farthest end=${position()}" }
            }
        }
        val after = Debug.getRuntimeStats()
        fun change(name: String) = after.getValue(name).toLong() - before.getValue(name).toLong()
        val deltas = rows.sumOf { row -> row.count { it == '.' } }
        check(deltas == if (stream) 600 else 0)
        val sorted = frames.sorted()
        fun p(q: Int) = sorted[(sorted.size * q - 1) / 100] / 1000
        return "renderer=$renderer round=$round deltas=$deltas steps=${driver.step} elapsedUs=$elapsedUs " +
            "frames=${sorted.size} p95Us=${p(95)} p99Us=${p(99)} deadlineMisses=$missed " +
            "over100ms=${sorted.count { it > 100_000_000L }} droppedReports=$dropped " +
            "allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")}"
    }
}
