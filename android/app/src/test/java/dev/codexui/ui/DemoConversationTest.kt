package dev.codexui.ui

import dev.codexui.domain.ConnectionStatus
import dev.codexui.ui.conversation.DemoConversation
import dev.codexui.ui.conversation.DemoHistory
import dev.codexui.ui.conversation.conversationRows
import dev.codexui.ui.conversation.parseReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoConversationTest {
    @Test fun replyAndOutputGrowWithoutReplacingTheTool() {
        val first = DemoConversation.snapshot(0, false)
        val command = first.items.values.single { it.type == "commandExecution" }
        var output = ""
        var reply = ""
        for (frame in 0..DemoConversation.lastFrame) {
            val state = DemoConversation.snapshot(frame, false)
            assertEquals(ConnectionStatus.DISCONNECTED, state.connection)
            assertFalse(state.canSend)
            val rows = conversationRows(state.items.values)
            assertEquals(2, rows.size)
            val tool = rows.last().activity.first()
            assertEquals(command.key, tool.key)
            assertTrue(tool.output.startsWith(output))
            output = tool.output
            val text = rows.last().message?.text.orEmpty()
            assertTrue(text.startsWith(reply))
            reply = text
            assertEquals(frame < DemoConversation.lastFrame, state.busy)
        }
        assertTrue(output.contains("再次测试"))
        assertTrue(reply.endsWith("50 秒。"))
        assertEquals(first, DemoConversation.snapshot(0, false))
    }

    @Test fun interruptStopsTheCurrentFrameWithoutInventingAFinalReply() {
        for (frame in 0 until DemoConversation.lastFrame) {
            val playing = DemoConversation.snapshot(frame, false)
            val stopped = DemoConversation.snapshot(frame, true)
            assertEquals("interrupted", stopped.finishedTurns.getValue(checkNotNull(playing.turnId)))
            assertFalse(stopped.busy)
            assertTrue(stopped.items.values.all { it.completed })
            assertEquals(playing.items.mapValues { it.value.text to it.value.output },
                stopped.items.mapValues { it.value.text to it.value.output })
        }
    }

    @Test fun sampleHistoryHasUniqueKeysAndOnlyLocalReadOnlyPreviews() {
        val playback = DemoConversation.snapshot(1, false)
        val threads = DemoHistory.pending + DemoHistory.ready
        assertEquals(200, threads.map { it.id }.distinct().size)
        for (row in threads) {
            val preview = DemoHistory.preview(row, playback)
            assertEquals(row.id, preview.threadId)
            assertEquals(ConnectionStatus.DISCONNECTED, preview.connection)
            assertFalse(preview.canSend)
            assertTrue(preview.events.isEmpty() && preview.requests.isEmpty() && preview.allThreads.isEmpty())
        }
        assertEquals(playback, DemoHistory.preview(threads.first(), playback))
        val sample = DemoHistory.preview(threads[1], playback)
        val blocks = parseReply(sample.items.values.last().text)
        assertEquals("kotlin", blocks[1].language)
        assertEquals("50 秒", blocks.last().table[1][2].text.text)
        val failed = DemoHistory.preview(threads[2], playback)
        val command = conversationRows(failed.items.values).last().activity.single()
        assertEquals("failed", failed.finishedTurns[command.turnId])
        assertTrue(command.output.contains("实际 60 秒"))
    }
}
