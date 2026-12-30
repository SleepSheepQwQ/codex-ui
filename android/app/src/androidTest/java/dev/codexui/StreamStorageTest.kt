package dev.codexui

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.MAX_TOOL_OUTPUT
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.withEvent
import dev.codexui.domain.withItem
import dev.codexui.state.CodexReducer
import dev.codexui.state.toggleThreadCheck
import dev.codexui.transport.CodexMessage
import dev.codexui.transport.SocketMailbox
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

// Isolate storage costs from parsing, text concatenation, Compose and network
// activity. Prebuild all three indexes; this compares replacements, not inserts.
@RunWith(AndroidJUnit4::class)
class StreamStorageTest {
    // e575363, retained here only as the same-process comparison for pagination.
    private fun rebuildHistory(state: ConversationState, page: CodexAction.ThreadsLoaded): ConversationState {
        val previous = state.allThreads.associateBy { it.id }
        val listed = linkedMapOf<String, ThreadSummary>()
        if (page.append) {
            for (row in state.threads) if (row.id !in state.retainedThreadIds) listed[row.id] = row
        }
        for (row in page.threads) listed[row.id] = row.withFallback(listed[row.id] ?: previous[row.id])
        val retained = state.threads.filter { it.id in state.checkedThreads && it.id !in listed }
        return state.copy(
            threadTitle = listed[state.threadId]?.let { it.name ?: it.preview } ?: state.threadTitle,
            newThreads = state.newThreads.filterNot { it.id in listed },
            threads = listed.values + retained,
            retainedThreadIds = retained.mapTo(mutableSetOf()) { it.id },
            threadsCursor = page.nextCursor,
            loadingThreads = false,
        )
    }

    @Test fun compareHistoryPages() {
        val pages = List(30) { p ->
            val rows = List(100) { i -> ThreadSummary("id-${p * 99 + i}", updatedAt = p.toLong()) }
            CodexAction.ThreadsLoaded(rows, if (p == 29) null else "page-${p + 1}", append = p != 0)
        }
        val initial = ConversationState(
            newThreads = listOf(ThreadSummary("id-1000", name = "local")),
            threads = listOf(ThreadSummary("id-2000", cwd = "/example")),
            threadId = "id-1000", checkedThreads = setOf("id-1000", "id-2000"),
        )
        val expected = pages.runningFold(initial, ::rebuildHistory)
        assertEquals(2971, expected.last().threads.size)
        val samples = mutableListOf<String>()
        for (round in 0..4) for (offset in 0..1) {
            val pageOnly = (round + offset) % 2 == 0
            val before = Debug.getRuntimeStats()
            val start = System.nanoTime()
            val snapshots = pages.runningFold(initial) { state, page ->
                if (pageOnly) CodexReducer.reduce(state, page) else rebuildHistory(state, page)
            }
            val elapsedUs = (System.nanoTime() - start) / 1000
            val after = Debug.getRuntimeStats()
            fun change(key: String) = after.getValue(key).toLong() - before.getValue(key).toLong()
            assertEquals(expected, snapshots)
            if (round > 0) samples += "pageOnly=$pageOnly round=$round pages=${pages.size} " +
                "rows=${snapshots.last().threads.size} elapsedUs=$elapsedUs " +
                "allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")}"
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("history-pages.txt").bufferedWriter().use {
            for (line in samples) it.appendLine(line)
        }
    }

    // Measure just the state transition, not touch latency or frame time.
    @Test fun compareHistorySelection() {
        val rows = List(1000) { ThreadSummary("id-$it") }
        val initial = ConversationState(connection = ConnectionStatus.CONNECTED,
            newThreads = rows.take(10), threads = rows.drop(10))
        val ids = List(300) { rows[(it * 97) % rows.size].id }
        val taps = ids + ids.asReversed()
        val expected = ids.toSet()
        val samples = mutableListOf<String>()
        for (round in 0..4) for (offset in 0..1) {
            val incremental = (round + offset) % 2 == 0
            var state = initial
            var halfway = emptySet<String>()
            val before = Debug.getRuntimeStats()
            val start = System.nanoTime()
            for ((i, id) in taps.withIndex()) {
                state = if (incremental) state.toggleThreadCheck(id) else {
                    // Original row callback and ConnectionSession.checkThreads.
                    val old = state.checkedThreads
                    val requested = if (id in old) old - id else old + id
                    val checked = requested.intersect(state.allThreads.map { it.id }.toSet())
                    state.copy(checkedThreads = checked, threadFailures = state.threadFailures.filterKeys { it in checked })
                }
                check(state.checkedThreads.size == minOf(i + 1, taps.size - i - 1))
                check((id in state.checkedThreads) == (i < ids.size))
                if (i + 1 == ids.size) halfway = state.checkedThreads
            }
            val elapsedUs = (System.nanoTime() - start) / 1000
            val after = Debug.getRuntimeStats()
            fun change(key: String) = after.getValue(key).toLong() - before.getValue(key).toLong()
            assertEquals(expected, halfway)
            assertEquals(initial, state)
            if (round > 0) samples += "incremental=$incremental round=$round rows=${rows.size} taps=${taps.size} " +
                "elapsedUs=$elapsedUs allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")}"
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("history-selection.txt").bufferedWriter().use {
            for (line in samples) it.appendLine(line)
        }
    }

    // Same process, same input, alternating order. Include the cost of reading
    // the result, both on every delta and once per full mailbox slice.
    @Test fun compareStreamText() {
        val initial = "原始内容012345".repeat(2000)
        val deltas = List(600) { "新增$it😀\n" }
        val samples = mutableListOf<String>()
        for (limit in listOf(Int.MAX_VALUE, MAX_TOOL_OUTPUT)) for (readEvery in listOf(1, 32)) {
            val mode = if (limit == MAX_TOOL_OUTPUT) "log" else "reply"
            val expected = mutableListOf<String>()
            var reference = initial
            for ((i, delta) in deltas.withIndex()) {
                reference = (reference + delta).takeLast(limit)
                if (reference.first().isLowSurrogate()) reference = reference.drop(1)
                if ((i + 1) % readEvery == 0 || i == deltas.lastIndex) expected += reference
            }
            for (round in 0..4) for (offset in 0..1) {
                val chunks = (round + offset) % 2 == 0
                val reads = ArrayList<String>(expected.size)
                var flat = initial
                var text = StreamText.of(initial)
                val before = Debug.getRuntimeStats()
                val start = System.nanoTime()
                for ((i, delta) in deltas.withIndex()) {
                    if (chunks) {
                        text = text.append(delta, limit)
                    } else {
                        val all = flat + delta
                        var cut = (all.length - limit).coerceAtLeast(0)
                        if (cut > 0 && all[cut].isLowSurrogate() && all[cut - 1].isHighSurrogate()) cut++
                        flat = all.substring(cut)
                    }
                    if ((i + 1) % readEvery == 0 || i == deltas.lastIndex) {
                        reads += if (chunks) text.toString() else flat
                    }
                }
                val elapsedUs = (System.nanoTime() - start) / 1000
                val after = Debug.getRuntimeStats()
                fun change(key: String) = after.getValue(key).toLong() - before.getValue(key).toLong()
                assertEquals(expected.size, reads.size)
                for (i in reads.indices) assertEquals(expected[i], reads[i])
                if (round > 0) samples += "text=$mode readEvery=$readEvery chunks=$chunks round=$round " +
                    "deltas=${deltas.size} reads=${reads.size} elapsedUs=$elapsedUs " +
                    "allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")}"
            }
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("stream-text.txt").bufferedWriter().use {
            for (line in samples) it.appendLine(line)
        }
    }

    // Isolate main-loop fairness from the network. Both paths have the same
    // 600 frames ready before the collector starts. This is not a frame time.
    @Test fun queuedBurstLetsMainRunBeforeDrain() = runBlocking {
        val frames = List(600) { index ->
            val params = buildJsonObject {
                put("threadId", "t")
                put("turnId", "r")
                put("itemId", "i${index % 200}")
                put("delta", "$index,")
            }
            SocketMailbox.Entry(1L, CodexMessage.Notification("item/agentMessage/delta", params))
        }
        val expected = List(200) { "$it,${it + 200},${it + 400}," }
        val samples = mutableListOf<String>()
        for (round in 0..4) for (offset in 0..1) {
            val sliced = (round + offset) % 2 == 1
            val source = if (sliced) {
                val mailbox = SocketMailbox()
                frames.forEach { check(mailbox.offer(it)) }
                mailbox.entries
            } else {
                val channel = Channel<SocketMailbox.Entry>(frames.size)
                frames.forEach { check(channel.trySend(it).isSuccess) }
                channel.receiveAsFlow()
            }
            var state = ConversationState(threadId = "t", turnId = "r")
            var processed = 0
            var atProbe = -1
            var waitUs = -1L
            val totalUs = withContext(Dispatchers.Main) {
                val start = System.nanoTime()
                // Dispatch, not Main.immediate: queue a sibling behind this task.
                val probe = launch(Dispatchers.Main) {
                    waitUs = (System.nanoTime() - start) / 1000
                    atProbe = processed
                }
                source.take(frames.size).collect { entry ->
                    val note = entry.message as CodexMessage.Notification
                    state = CodexReducer.reduce(state, CodexAction.Notification(CodexEvent(note.method, note.params)))
                    processed++
                }
                val elapsed = (System.nanoTime() - start) / 1000
                probe.join()
                elapsed
            }
            assertEquals(expected, state.items.values.map { it.text })
            assertEquals(500, state.events.size)
            if (sliced) assertTrue("probe ran at $atProbe", atProbe in 1..32)
            else assertEquals(frames.size, atProbe)
            if (round > 0) samples += "sliced=$sliced round=$round processed=$processed " +
                "atProbe=$atProbe waitUs=$waitUs totalUs=$totalUs"
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("stream-dispatch.txt").bufferedWriter().use {
            for (line in samples) it.appendLine(line)
        }
    }

    @Test fun compareSnapshotUpdates() {
        val history = List(1000) { StreamItem("a", "agentMessage", "Reply $it", "t$it", true) }
        val tools = List(30) { StreamItem("c$it", "commandExecution", "test $it", "live") }
        val initial = history + tools
        // ART can report the same allocation counter across a very short
        // 600-update window. Sample four times as much work in every mode.
        val updates = List(2400) { i -> tools[i % tools.size].copy(log = StreamText.of("line $i")) }
        val notifications = List(updates.size) { CodexEvent("sample", JsonObject(emptyMap()), it.toLong()) }
        val expected = history + updates.takeLast(tools.size)
        val modes = listOf("copy", "chunks", "ordered")
        val samples = mutableListOf<String>()
        // Rotate measurement order and give each path an unreported warmup.
        for (round in 0..3) for (offset in modes.indices) {
            val mode = modes[(round + offset) % modes.size]
            var items = initial.associateBy { it.key }
            if (mode == "ordered") items = items.toPersistentMap()
            val indices = initial.indices.associateBy { initial[it].key }
            var blocks = initial.chunked(32).map { it.toTypedArray() }.toTypedArray()
            var events = emptyList<CodexEvent>()
            val before = Debug.getRuntimeStats()
            val start = System.nanoTime()
            for ((i, update) in updates.withIndex()) {
                val event = notifications[i]
                events = if (mode == "copy") (events + event).takeLast(500) else events.withEvent(event)
                when (mode) {
                    "copy" -> items = items + (update.key to update)
                    "ordered" -> items = items.withItem(update)
                    "chunks" -> {
                        val index = indices.getValue(update.key)
                        val slot = index / 32
                        blocks = blocks.copyOf()
                        blocks[slot] = blocks[slot].copyOf()
                        blocks[slot][index % 32] = update
                    }
                }
            }
            val elapsedUs = (System.nanoTime() - start) / 1000
            val after = Debug.getRuntimeStats()
            fun change(key: String) = after.getValue(key).toLong() - before.getValue(key).toLong()
            assertEquals(expected, if (mode == "chunks") blocks.flatten() else items.values.toList())
            assertEquals(notifications.takeLast(500), events)
            if (round > 0) samples += "storage=$mode round=$round rows=1000 tools=30 updates=${updates.size} " +
                "elapsedUs=$elapsedUs allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")}"
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("stream-storage.txt").bufferedWriter().use {
            for (line in samples) it.appendLine(line)
        }
    }
}
