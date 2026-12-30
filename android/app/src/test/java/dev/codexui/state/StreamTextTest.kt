package dev.codexui.state

import dev.codexui.domain.MAX_TOOL_OUTPUT
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.withToolOutput
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTextTest {
    @Test fun replySnapshotsCompareByContentAndShareTheirStringWithReaders() {
        val start = StreamText.of(" ".repeat(256))
        assertTrue(start.isBlank())
        val blank = start.append("\t\n".repeat(400))
        assertTrue(blank.isBlank())
        val visible = blank.append("答").append("复")
        assertFalse(visible.isBlank())
        val expected = " ".repeat(256) + "\t\n".repeat(400) + "答复"
        val flat = StreamText.of(expected)
        assertEquals(visible, flat)
        assertEquals(flat, visible)
        assertNotEquals(visible, StreamText.of("!" + expected.drop(1)))
        assertEquals(expected, visible.toString())
        assertEquals(flat.hashCode(), visible.hashCode())
        assertSame(visible.toString(), visible.toString())
        assertSame(visible, visible.append(""))
        assertEquals(expected.dropLast(2), blank.toString())
    }

    @Test fun rollingCutsHandlePairsAtBlockAndDeltaBoundaries() {
        val tail = "a".repeat(MAX_TOOL_OUTPUT - 1)
        val high = StreamText.of("b".repeat(255) + "\uD83D")
        val split = high.append("\uDE00").append(tail, MAX_TOOL_OUTPUT)
        assertEquals(tail, split.toString())
        assertEquals(tail, high.append("\uDE00$tail", MAX_TOOL_OUTPUT).toString())
        assertEquals("\uDE00$tail", StreamText.of("").append("\uDE00$tail", MAX_TOOL_OUTPUT).toString())
        assertEquals(tail, high.append("xxx😀$tail", MAX_TOOL_OUTPUT).toString())
        assertEquals("😀$tail".dropLast(1), high.append("\uDE00" + tail.dropLast(1), MAX_TOOL_OUTPUT).toString())
    }

    @Test fun thousandsOfMixedEditsMatchFlatReferenceAndPreserveOldSnapshots() {
        val random = Random(182)
        var item = StreamItem("c", "commandExecution")
        var expected = ""
        var truncated = false
        val saved = mutableListOf<Pair<StreamItem, String>>()
        repeat(3000) { index ->
            val value = when {
                index % 719 == 0 -> "😀".repeat(MAX_TOOL_OUTPUT)
                index % 43 == 0 -> "中".repeat(random.nextInt(300, 1400))
                else -> listOf("字", "1", "😀", "\r\n", " ", "").random(random)
            }
            val append = index % 1103 != 0
            item = item.withToolOutput(value, append)
            val full = if (append) expected + value else value
            var cut = (full.length - MAX_TOOL_OUTPUT).coerceAtLeast(0)
            if (cut > 0 && full[cut].isLowSurrogate() && full[cut - 1].isHighSurrogate()) cut++
            truncated = cut > 0 || (append && truncated)
            expected = full.substring(cut)
            assertEquals(truncated, item.outputTruncated)
            assertEquals(StreamText.of(expected), item.log)
            if (index % 97 == 0) saved += item to expected
        }
        for ((snapshot, output) in saved) assertEquals(output, snapshot.output)
    }
}
