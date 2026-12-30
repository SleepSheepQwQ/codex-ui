package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.groupingKey
import dev.codexui.domain.withItem
import dev.codexui.ui.conversation.ConversationRowKeys
import dev.codexui.ui.conversation.conversationRows
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class StreamSnapshotsTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun ConversationState.note(method: String, params: String) =
        CodexReducer.reduce(this, CodexAction.Notification(CodexEvent(method, obj(params))))

    @Test fun eventWindowWrapsWithoutOverwritingEarlierStates() {
        val events = List(1537) { CodexEvent("sample", JsonObject(emptyMap()), it.toLong()) }
        var state = ConversationState(events = events.take(499))
        val snapshots = mutableListOf<ConversationState>()
        for (index in 499 until events.size) {
            state = CodexReducer.reduce(state, CodexAction.Notification(events[index]))
            if (index in listOf(499, 500, 999, 1000, 1536)) snapshots += state
        }
        for ((snapshot, end) in snapshots.zip(listOf(500, 501, 1000, 1001, 1537))) {
            val expected = events.subList(end - 500, end)
            assertEquals(expected, snapshot.events)
            assertEquals(snapshot.events, expected)
            assertEquals(expected.hashCode(), snapshot.events.hashCode())
            assertThrows(IndexOutOfBoundsException::class.java) { snapshot.events[-1] }
            assertThrows(IndexOutOfBoundsException::class.java) { snapshot.events[500] }
        }
        val fresh = CodexReducer.reduce(state, CodexAction.ThreadSelected("other"))
        assertEquals(emptyList<CodexEvent>(), fresh.events)
    }

    @Test fun rowMembershipChangesOnlyOnStructuralEdits() {
        val command = StreamItem("c", "commandExecution", "build", "r")
        val blank = StreamItem("a", "agentMessage", " ", "r")
        val pending = emptyMap<String, StreamItem>().withItem(command).withItem(blank)
        val reply = blank.copy(body = StreamText.of("first"))
        val visible = pending.withItem(reply)
        assertNotSame(pending.groupingKey, visible.groupingKey)
        val keys = ConversationRowKeys(conversationRows(visible.values).single())
        val updated = visible.withItem(command.copy(log = StreamText.of("new"), status = "failed"))
            .withItem(reply.copy(body = StreamText.of("corrected")))
        assertSame(visible.groupingKey, updated.groupingKey)
        assertEquals(conversationRows(updated.values).single(), keys.resolve(updated))
        assertEquals("new", keys.resolve(updated).activity.single().output)
        assertEquals(1, keys.resolve(updated).summary().failures)
        assertEquals("first", keys.resolve(visible).message?.text)
        assertEquals("", keys.resolve(visible).activity.single().output)
        assertNotSame(updated.groupingKey, updated.withItem(blank).groupingKey)
        assertNotSame(updated.groupingKey, updated.withItem(reply.copy(type = "userMessage")).groupingKey)
        assertNotSame(updated.groupingKey, updated.withItem(command.copy(turnId = "next")).groupingKey)
    }

    @Test fun pagingDuringStreamingKeepsOrderAndResolvesFinalCorrections() {
        val active = obj("""{"id":"r","status":"inProgress","items":[
            {"id":"a","type":"agentMessage","text":"x"},{"id":"c","type":"commandExecution"}]}""")
        val old = obj("""{"id":"old","status":"completed","items":[
            {"id":"a","type":"agentMessage","text":"old"}]}""")
        val selected = CodexReducer.reduce(ConversationState(),
            CodexAction.ThreadSelected("t", turns = listOf(active), historyCursor = "older"))
        val live = selected.note("item/agentMessage/delta", """{"itemId":"a","delta":"y"}""")
        val paged = CodexReducer.reduce(live, CodexAction.OlderTurns("t", "older", listOf(old, active), null))
        assertNotSame(live.items.groupingKey, paged.items.groupingKey)
        val streaming = paged.note("item/commandExecution/outputDelta", """{"itemId":"c","delta":"log"}""")
        val done = streaming.note("turn/completed", """{"turn":{"id":"r","status":"completed","items":[
            {"id":"a","type":"agentMessage","text":"final"}]}}""")
        assertEquals(listOf("old", "final", ""), done.items.values.map { it.text })
        assertEquals("log", done.items.values.last().output)
        assertEquals(listOf(true, true, true), done.items.values.map { it.completed })
        assertEquals("xy", live.items.values.first().text)
        assertEquals("", paged.items.values.last().output)
        assertSame(done, done.note("item/agentMessage/delta", """{"turnId":"r","itemId":"a","delta":"late"}"""))
    }

    @Test fun interleavedEditsMatchOrderedMapIncludingHashCollisions() {
        val prior = linkedMapOf<String, StreamItem>()
        var items = emptyMap<String, StreamItem>()
        for (i in 0 until 600) {
            val item = StreamItem(if (i % 2 == 0) "Aa" else "BB", "agentMessage", "$i", "t${i % 101}")
            prior[item.key] = item
            items = items.withItem(item)
            assertSame(items, items.withItem(item.copy()))
        }
        assertEquals(prior.keys.toList(), items.keys.toList())
        assertEquals(prior.values.toList(), items.values.toList())
        assertEquals(prior, items)
        assertEquals(items, prior)
        assertEquals(prior.hashCode(), items.hashCode())
    }
}
