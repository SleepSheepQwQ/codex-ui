package dev.codexui

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.withEvent
import dev.codexui.domain.withItem
import dev.codexui.state.CodexReducer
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
        val updates = List(2400) { i -> tools[i % tools.size].copy(output = "line $i") }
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
