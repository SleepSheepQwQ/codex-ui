package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.MAX_TOOL_OUTPUT
import dev.codexui.domain.ModelOption
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.ThreadChoice
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.string
import dev.codexui.domain.toPluginContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexReducerTest {
    private fun ConversationState.note(method: String, raw: String) = CodexReducer.reduce(
        this, CodexAction.Notification(CodexEvent(method, Json.parseToJsonElement(raw).jsonObject)),
    )

    @Test
    fun reducesTurnLifecycleAndAgentDelta() {
        val started = CodexReducer.reduce(
            ConversationState(),
            CodexAction.Notification(
                CodexEvent(
                    "turn/started",
                    buildJsonObject { put("turnId", "turn-1") },
                ),
            ),
        )
        assertTrue(started.busy)
        assertEquals("turn-1", started.turnId)

        val streaming = CodexReducer.reduce(
            started,
            CodexAction.Notification(
                CodexEvent(
                    "item/agentMessage/delta",
                    buildJsonObject {
                        put("itemId", "item-1")
                        put("delta", "hello")
                    },
                ),
            ),
        )
        assertEquals("hello", streaming.items.values.single { it.id == "item-1" }.text)
        assertEquals("hello", streaming.lastAgentText)

        val completed = CodexReducer.reduce(
            streaming,
            CodexAction.Notification(
                CodexEvent("turn/completed", buildJsonObject {}),
            ),
        )
        assertEquals(false, completed.busy)
        assertEquals(1, completed.turnCount)
        assertEquals(ConnectionStatus.DISCONNECTED, completed.connection)
    }

    @Test
    fun ignoresUnscopedCompletionWhenNoTurnIsActive() {
        val state = ConversationState(threadId = "thread-1", turnCount = 4)
        val result = CodexReducer.reduce(
            state,
            CodexAction.Notification(CodexEvent("turn/completed", buildJsonObject {})),
        )
        assertEquals(state, result)
    }

    @Test
    fun terminalNotificationsWinOverDelayedAcknowledgementsAndDuplicateEvents() {
        for (status in listOf("failed", "completed", "interrupted")) {
            val initial = ConversationState(threadId = "t", submitting = true, lastReply = StreamText.of("previous"))
            val start = """{"threadId":"t","turn":{"id":"r","status":"inProgress","items":[]}}"""
            val active = initial.note("turn/started", start)
                .note("thread/status/changed", """{"threadId":"t","status":{"type":"idle"}}""")
            assertTrue(active.busy)
            assertNull(active.lastAgentText)
            val error = if (status == "failed") """{"message":"failed to run"}""" else "null"
            val terminal = """{"threadId":"t","turn":{"id":"r","status":"$status","items":[],"error":$error}}"""
            assertSame(initial, initial.note("turn/completed", terminal)) // An unrelated UI submission.
            val fast = initial.copy(awaitingTurn = true).note("turn/completed", terminal)
            assertEquals(1, fast.turnCount)
            assertNull(fast.lastAgentText)
            assertSame(fast, CodexReducer.reduce(fast, CodexAction.TurnSelected("r", "t")))
            val done = active.note("turn/completed", terminal)
            assertFalse(done.busy)
            assertEquals(status, done.lastTurnStatus)
            assertEquals(if (status == "failed") "failed to run" else null, done.lastError?.string("message"))
            assertEquals(1, done.turnCount)
            assertSame(done, CodexReducer.reduce(done, CodexAction.TurnSelected("r", "t")))
            assertSame(done, CodexReducer.reduce(done, CodexAction.TurnSelected("new", "other")))
            assertSame(done, done.note("turn/started", start))
            assertSame(done, done.note("turn/completed", terminal))
            assertSame(done, done.note("item/agentMessage/delta",
                """{"threadId":"t","turnId":"r","itemId":"i","delta":"late"}"""))
        }
    }

    @Test
    fun turnOutcomesSurvivePagingWithoutOverwritingToolResultsOrLeakingToAnotherThread() {
        val current = ConversationState(threadId = "t", turnId = "r", busy = true, historyCursor = "p2")
            .note("item/completed", """{"turnId":"r","item":{
                "id":"cmd","type":"commandExecution","status":"completed","aggregatedOutput":"ok"}}""")
            .note("turn/completed", """{"turn":{"id":"r","status":"interrupted","items":[]}}""")
        assertEquals("interrupted", current.finishedTurns["r"])
        assertEquals("completed", current.items.values.single().status)
        val older = Json.parseToJsonElement("""{"id":"old","status":"failed","items":[
            {"id":"cmd","type":"commandExecution","command":"previous"}]}""").jsonObject
        val paged = CodexReducer.reduce(current, CodexAction.OlderTurns("t", "p2", listOf(older), null))
        assertEquals(mapOf("r" to "interrupted", "old" to "failed"), paged.finishedTurns)
        assertEquals("r", paged.lastFinishedTurnId)
        assertEquals(2, paged.items.size)
        assertTrue(CodexReducer.reduce(paged, CodexAction.ThreadSelected("new")).finishedTurns.isEmpty())
        assertTrue(CodexReducer.reduce(paged,
            CodexAction.ThreadRemoved("t", ThreadOperation.ARCHIVE)).finishedTurns.isEmpty())
    }

    @Test
    fun combinesReasoningAndToolOutputAndPreservesMeasuredUsage() {
        val streaming = ConversationState(threadId = "t", busy = true, turnId = "r")
            .note("item/reasoning/summaryTextDelta", """{"turnId":"r","itemId":"think","delta":"plan"}""")
            .note("item/commandExecution/outputDelta", """{"turnId":"r","itemId":"cmd","delta":"out"}""")
            .note("item/fileChange/outputDelta", """{"turnId":"r","itemId":"patch","delta":"diff"}""")
            .note("thread/tokenUsage/updated", """
                {"threadId":"t","turnId":"r","tokenUsage":{"modelContextWindow":200,
                 "last":{"inputTokens":60,"cachedInputTokens":10},
                 "total":{"totalTokens":540,"outputTokens":42}}}
            """)
        val done = streaming.note("turn/completed", """
            {"threadId":"t","turn":{"id":"r","status":"completed","items":[
              {"id":"cmd","type":"commandExecution","command":"pwd","aggregatedOutput":null},
              {"id":"answer","type":"agentMessage","text":"answer"}]}}
        """)
        val rows = done.items.values.associateBy { it.id }
        assertTrue(rows.values.all { it.completed })
        assertEquals("plan", rows.getValue("think").text)
        assertEquals("out", rows.getValue("cmd").output)
        assertEquals("pwd", rows.getValue("cmd").text)
        assertEquals("diff", rows.getValue("patch").output)
        val context = done.toPluginContext()
        assertEquals("answer", context.lastAgentText)
        assertEquals(140L, context.free)
        assertEquals(540L, context.usedTotal)
        assertEquals(42L, context.output)
        assertEquals(10L, context.cached)
        assertEquals(30.0, checkNotNull(context.usedPercent), 0.001)
    }

    @Test
    fun outputLimitKeepsWholeCodePointsAndAnOmittedSnapshotKeepsTheWarning() {
        val tail = "x".repeat(MAX_TOOL_OUTPUT - 2)
        for (type in listOf("commandExecution", "fileChange")) {
            val method = "item/$type/outputDelta"
            val exact = ConversationState(threadId = "t", turnId = "r")
                .note(method, """{"itemId":"i","delta":"😀$tail"}""")
            assertEquals("😀$tail", exact.items.values.single().output)
            assertFalse(exact.items.values.single().outputTruncated)

            val cut = exact.note(method, """{"itemId":"i","delta":"A"}""")
            assertEquals("${tail}A", cut.items.values.single().output)
            assertTrue(cut.items.values.single().outputTruncated)
            // Dropping a whole pair left one free unit. Filling it must not clear the warning.
            val done = cut.note(method, """{"itemId":"i","delta":"B"}""")
                .note("item/completed", """{"item":{"id":"i","type":"$type","aggregatedOutput":null}}""")
            assertEquals("${tail}AB", done.items.values.single().output)
            assertTrue(done.items.values.single().outputTruncated)
        }
    }

    @Test
    fun outputSnapshotsReplaceStreamAndApplyTheSameLimitInHistory() {
        val tail = "a".repeat(MAX_TOOL_OUTPUT - 1)
        val snapshot = """{"id":"i","type":"commandExecution","aggregatedOutput":"before😀$tail"}"""
        val turn = Json.parseToJsonElement("""{"id":"r","status":"completed","items":[$snapshot]}""").jsonObject
        val history = CodexReducer.reduce(ConversationState(),
            CodexAction.ThreadSelected("t", turns = listOf(turn)))
        val live = ConversationState(threadId = "t", turnId = "r")
            .note("item/commandExecution/outputDelta", """{"itemId":"i","delta":"earlier"}""")
            .note("item/completed", """{"item":$snapshot}""")
        assertEquals(history.items, live.items)
        assertEquals(tail, live.items.values.single().output)
        assertTrue(live.items.values.single().outputTruncated)

        val final = live.note("turn/completed", """{"turn":{"id":"r","status":"completed","items":[
            {"id":"i","type":"commandExecution","aggregatedOutput":"  corrected\n"}]}}""")
        assertEquals("  corrected\n", final.items.values.single().output)
        assertFalse(final.items.values.single().outputTruncated)
    }

    @Test
    fun delayedIndexMovesOnlyListedIdsAndKeepsSelectionAndMetadata() {
        fun create(id: String) = CodexAction.ThreadSelected(
            id, createdThread = ThreadSummary(id, name = "Local $id", cwd = "/work/$id"),
        )
        val c = ThreadSummary("C")
        val initial = ConversationState(threads = listOf(c), model = "m")
        val a = CodexReducer.reduce(initial, create("A"))
        val b = CodexReducer.reduce(a, create("B"))
        val refreshed = CodexReducer.reduce(b, CodexAction.ThreadsLoaded(listOf(c), "p2"))
        assertEquals(listOf("B", "A"), refreshed.newThreads.map { it.id })
        assertEquals(listOf(c), refreshed.threads)
        assertEquals("B", refreshed.threadId)
        val checked = refreshed.copy(
            checkedThreads = setOf("A", "B"), threadChoices = mapOf("A" to ThreadChoice("m")),
        )
        val page = CodexAction.ThreadsLoaded(
            listOf(c, ThreadSummary("A", name = "Server A"), ThreadSummary("A", preview = "first")),
            append = true,
        )
        val adopted = CodexReducer.reduce(checked, page)
        assertEquals(listOf("B"), adopted.newThreads.map { it.id })
        assertEquals(listOf(c, ThreadSummary("A", "Server A", "first", "/work/A")), adopted.threads)
        assertEquals(checked.threadId, adopted.threadId)
        assertEquals(checked.threadChoices, adopted.threadChoices)
        assertEquals(checked.checkedThreads, adopted.checkedThreads)
        assertEquals(adopted, CodexReducer.reduce(adopted, page))
        val delayed = adopted.note("thread/started", """{"thread":{"id":"A"}}""")
        assertEquals(adopted, delayed)
        val cleared = CodexReducer.reduce(adopted, CodexAction.ThreadsLoaded(emptyList()))
        assertEquals(listOf("B"), cleared.newThreads.map { it.id })
        assertEquals(listOf("A"), cleared.threads.map { it.id })
    }

    @Test
    fun overlappingPagesKeepReadySlotsAndReleaseRetainedRowsInServerOrder() {
        val a = ThreadSummary("A", name = "local", cwd = "/a")
        val b = ThreadSummary("B", preview = "original", updatedAt = 1L)
        val c = ThreadSummary("C", name = "retained")
        val d = ThreadSummary("D")
        val e = ThreadSummary("E")
        val initial = ConversationState(
            newThreads = listOf(a), threads = listOf(b, c, d, e), threadId = "B",
            checkedThreads = setOf("A", "C", "D", "E"), threadFailures = mapOf("C" to "retry"),
        )
        val first = CodexReducer.reduce(initial, CodexAction.ThreadsLoaded(
            listOf(ThreadSummary("B"), ThreadSummary("X")), "next",
        ))
        assertEquals(setOf("C", "D", "E"), first.retainedThreadIds)
        assertEquals("original", first.threadTitle)
        val before = first.copy(checkedThreads = first.checkedThreads - "D", loadingThreads = true)
        val next = CodexReducer.reduce(before, CodexAction.ThreadsLoaded(listOf(
            ThreadSummary("Y"), ThreadSummary("B", name = "new"), ThreadSummary("A", preview = "indexed"),
            ThreadSummary("C", updatedAt = 2L), ThreadSummary("B", updatedAt = 3L),
            ThreadSummary("A", name = "server"), ThreadSummary("X"),
        ), append = true))
        assertEquals(listOf(
            b.copy(name = "new", updatedAt = 3L), ThreadSummary("X"), ThreadSummary("Y"),
            a.copy(name = "server", preview = "indexed"), c.copy(updatedAt = 2L), e,
        ), next.threads)
        assertSame(first.findThread("X"), next.findThread("X"))
        assertNull(next.findThread("D"))
        assertEquals("new", next.threadTitle)
        assertTrue(next.newThreads.isEmpty())
        assertEquals(setOf("E"), next.retainedThreadIds)
        assertEquals(before.checkedThreads, next.checkedThreads)
        assertEquals(before.threadFailures, next.threadFailures)
        assertNull(next.threadsCursor)
        assertFalse(next.loadingThreads)
        assertEquals(listOf("B", "X", "C", "D", "E"), before.threads.map { it.id })
        assertEquals(a, before.newThreads.single())
    }

    @Test
    fun alreadyListedIdsNeverMoveBackAndOnlyConfirmedStartsAddRows() {
        val listed = ConversationState(threads = listOf(ThreadSummary("A", name = "Listed")))
        val selected = CodexReducer.reduce(listed, CodexAction.ThreadSelected(
            "A", createdThread = ThreadSummary("A", name = "Early"),
        )).note("thread/started", """{"thread":{"id":"A"}}""")
        assertTrue(selected.newThreads.isEmpty())
        assertEquals(listed.threads, selected.threads)
        val resumed = CodexReducer.reduce(selected, CodexAction.ThreadSelected("unlisted"))
        assertTrue(resumed.newThreads.isEmpty())
        val pending = resumed.copy(newThreads = listOf(ThreadSummary("B")), checkedThreads = setOf("B"))
        for (op in ThreadOperation.values()) {
            val removed = CodexReducer.reduce(pending, CodexAction.ThreadRemoved("B", op))
            assertTrue(removed.newThreads.isEmpty())
            assertTrue(removed.checkedThreads.isEmpty())
            assertEquals(listed.threads, removed.threads)
        }
    }

    @Test
    fun refreshRetainsCheckedRowsAndRemovalClearsTheSelectedConversation() {
        val state = ConversationState(
            threadId = "current",
            threads = listOf(
                ThreadSummary("current"),
                ThreadSummary("later"),
            ),
            checkedThreads = setOf("later"),
            threadChoices = mapOf("later" to ThreadChoice("m", "high")),
            models = listOf(ModelOption("m", supportedEfforts = listOf("high"))),
            items = mapOf("1:t:item" to StreamItem("item", "agentMessage", "old")),
            busy = true,
            turnId = "turn",
        )
        val refreshed = CodexReducer.reduce(
            state,
            CodexAction.ThreadsLoaded(listOf(ThreadSummary("new")), nextCursor = "next"),
        )
        assertEquals(listOf("new", "later"), refreshed.threads.map { it.id })
        assertEquals(setOf("later"), refreshed.checkedThreads)

        val removedOther = CodexReducer.reduce(
            refreshed,
            CodexAction.ThreadRemoved("later", ThreadOperation.DELETE),
        )
        assertEquals(listOf("new"), removedOther.threads.map { it.id })
        assertTrue("later" !in removedOther.threadChoices)
        assertTrue(removedOther.checkedThreads.isEmpty())

        val removedCurrent = CodexReducer.reduce(
            state,
            CodexAction.ThreadRemoved("current", ThreadOperation.ARCHIVE),
        )
        assertNull(removedCurrent.threadId)
        assertFalse(removedCurrent.busy)
        assertTrue(removedCurrent.items.isEmpty())
        assertTrue(removedCurrent.threads.none { it.id == "current" })
    }

    @Test
    fun restoredChoiceWaitsForModelsWithoutBlockingSteeringOrHistory() {
        val initial = ConversationState(
            connection = ConnectionStatus.CONNECTED,
            threadChoices = mapOf("t" to ThreadChoice("saved", "high")),
        )
        val restored = CodexReducer.reduce(initial, CodexAction.ThreadSelected("t", model = "server"))
        assertTrue(restored.ready)
        assertFalse(restored.canSend)
        assertTrue(restored.copy(busy = true, turnId = "active").canSend)
        assertTrue(restored.copy(threadId = "other").canSend)
        assertFalse(CodexReducer.reduce(restored, CodexAction.ModelsLoaded(emptyList())).canSend)
        val loaded = CodexReducer.reduce(restored, CodexAction.ModelsLoaded(listOf(
            ModelOption("saved", supportedEfforts = listOf("high")),
        )))
        assertTrue(loaded.canSend)
        assertEquals("saved", loaded.model)
        assertEquals("high", loaded.effort)
    }

    @Test
    fun persistedThreadChoiceWinsWhenAThreadIsRestored() {
        val state = ConversationState(
            models = listOf(
                ModelOption("default", isDefault = true, defaultEffort = "low"),
                ModelOption("selected", supportedEfforts = listOf("high"), defaultEffort = "high"),
            ),
            threadChoices = mapOf("t" to ThreadChoice("selected", "high")),
        )
        val restored = CodexReducer.reduce(
            state,
            CodexAction.ThreadSelected(
                threadId = "t",
                turns = listOf(
                    buildJsonObject {
                        put("id", "turn")
                        put("status", "completed")
                        put("items", kotlinx.serialization.json.buildJsonArray {})
                    },
                ),
                model = "default",
                effort = "low",
            ),
        )
        assertEquals("selected", restored.model)
        assertEquals("high", restored.effort)
    }
}
