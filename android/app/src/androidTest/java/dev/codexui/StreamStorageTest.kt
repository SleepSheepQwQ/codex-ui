package dev.codexui

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.StreamItem
import dev.codexui.domain.withEvent
import dev.codexui.domain.withItem
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

// Isolate storage costs from parsing, text concatenation, Compose and network
// activity. Prebuild all three indexes; this compares replacements, not inserts.
@RunWith(AndroidJUnit4::class)
class StreamStorageTest {
    @Test fun compareSnapshotUpdates() {
        val history = List(1000) { StreamItem("a", "agentMessage", "Reply $it", "t$it", true) }
        val tools = List(30) { StreamItem("c$it", "commandExecution", "test $it", "live") }
        val initial = history + tools
        val updates = List(600) { i -> tools[i % tools.size].copy(output = "line $i") }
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
            if (round > 0) samples += "storage=$mode round=$round rows=1000 tools=30 updates=600 " +
                "elapsedUs=$elapsedUs allocatedBytes=${change("art.gc.bytes-allocated")} gc=${change("art.gc.gc-count")}"
        }
        PlatformTestStorageRegistry.getInstance().openOutputFile("stream-storage.txt").bufferedWriter().use {
            for (line in samples) it.appendLine(line)
        }
    }
}
