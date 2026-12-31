package dev.codexui.ui

import dev.codexui.domain.ConnectionStatus
import dev.codexui.ui.conversation.DemoConversation
import dev.codexui.ui.conversation.conversationRows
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
}
