package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.domain.ThreadChoice
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.ThreadSummary
import dev.codexui.transport.CodexWebSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionSessionTest {
    @Test
    fun dispatchesFourInterleavedThreadsBeforePageFilteringAndWhileBackgrounded() = withSession {
        connect()
        session.select(CodexAction.ThreadSelected("A"))
        for (id in listOf("A", "B", "C", "D")) {
            notification("turn/started", """{"threadId":"$id","turn":{"id":"r-$id"}}""")
            assertEquals(id, live.receive().threadId)
        }
        assertEquals(listOf("A", "B", "C", "D"), observed.map { it.threadId })
        assertFalse(observedStates.first().busy) // The callback runs before the page reducer.
        assertEquals(listOf("A"), pageEvents.map { it.threadId })
        assertEquals("A", ui.value.threadId)
        assertEquals("r-A", ui.value.turnId)
        session.setForeground(false)
        notification("turn/completed", """{"threadId":"B","turn":{"id":"r-B"}}""")
        assertEquals("B", live.receive().threadId)
        notification("turn/completed", """{"threadId":"A","turn":{"id":"r-A"}}""")
        assertEquals("A", live.receive().threadId)
        assertEquals(1, pageEvents.size)
        assertFalse(ui.value.busy)
    }

    @Test
    fun backgroundStartPreservesThePageAndRecentThreadButRecordsCreationAndChoice() = withSession {
        connect()
        session.select(CodexAction.ThreadSelected("front", cwd = "/front", model = "front"))
        ui.value = ui.value.copy(busy = true, turnId = "front-turn", lastAgentText = "keep")
        val before = ui.value
        val selectedCount = selected.size
        val creating = session.scope.async {
            session.start(ConversationState(model = "worker", effort = "high", cwd = "/worker"), background = true)
        }
        val request = socket.request("thread/start")
        assertTrue(ui.value.creatingThread)
        assertEquals(JsonPrimitive("worker"), request.getValue("params").jsonObject["model"])
        socket.reply(request, """{"thread":{"id":"worker-thread"},"model":"front"}""")
        assertEquals("worker-thread", creating.await())
        val choice = ThreadChoice("worker", "high")
        assertEquals(before.copy(
            newThreads = listOf(ThreadSummary("worker-thread", cwd = "/worker")),
            threadChoices = before.threadChoices + ("worker-thread" to choice),
        ), ui.value)
        assertEquals("front", recent[endpoint])
        assertEquals(selectedCount, selected.size)
        assertEquals(choice, savedChoices["worker-thread"])
        assertEquals("worker-thread", created.single().threadId)
        assertEquals("/worker", created.single().cwd)
        assertEquals("worker", created.single().model)
        assertTrue(created.single().turns.isEmpty())
    }

    @Test
    fun defaultStartStillSelectsAndNotifiesBothCreationAndSelection() = withSession {
        connect()
        val creating = session.scope.async { session.start(ui.value.copy(model = "worker", effort = "high")) }
        val request = socket.request("thread/start")
        socket.reply(request, """{"thread":{"id":"new"}}""")
        assertEquals("new", creating.await())
        assertEquals("new", ui.value.threadId)
        assertEquals("new", recent[endpoint])
        assertEquals("new", selected.single().threadId)
        assertEquals(ThreadChoice("worker", "high"), selected.single().threadChoices["new"])
        assertEquals("new", created.single().threadId)
    }

    @Test
    fun backgroundStartDoesNotDuplicateListedRowsOrPersistAnInvalidModelChoice() = withSession {
        connect()
        ui.value = ui.value.copy(threads = listOf(ThreadSummary("existing")))
        val creating = session.scope.async {
            session.start(ConversationState(model = "unknown", effort = "high"), background = true)
        }
        val request = socket.request("thread/start")
        socket.reply(request, """{"thread":{"id":"existing"}}""")
        assertEquals("existing", creating.await())
        assertTrue(ui.value.newThreads.isEmpty())
        assertEquals(listOf("existing"), ui.value.allThreads.map { it.id })
        assertTrue(ui.value.threadChoices.isEmpty())
        assertTrue(savedChoices.isEmpty())
        assertTrue(selected.isEmpty())
        assertTrue(recent.isEmpty())
    }

    @Test
    fun archiveAndDeletionDuringBackgroundStartCannotResurrectTheThread() = withSession {
        connect()
        for ((index, method) in listOf("thread/archived", "thread/deleted").withIndex()) {
            val id = "removed-$index"
            ui.value = ui.value.copy(threads = listOf(ThreadSummary(id)))
            val creating = session.scope.async { runCatching { session.start(background = true) } }
            val request = socket.request("thread/start")
            notification(method, """{"threadId":"$id"}""")
            assertEquals(method, live.receive().method)
            assertTrue(observedStates.last().allThreads.none { it.id == id })
            socket.reply(request, """{"thread":{"id":"$id"}}""")
            assertTrue(creating.await().isFailure)
            assertTrue(ui.value.ready)
            assertTrue(ui.value.allThreads.none { it.id == id })
        }
        assertTrue(created.isEmpty())
        assertTrue(selected.isEmpty())
        assertTrue(recent.isEmpty())
    }

    @Test
    fun successfulRemovalAcknowledgementInvalidatesObserversEvenWithoutANotification() = withSession {
        connect()
        for (operation in ThreadOperation.values()) {
            val id = operation.name
            ui.value = ui.value.copy(threads = listOf(ThreadSummary(id)))
            val removing = session.scope.async { session.removeThread(id, operation) }
            val request = socket.request(operation.method)
            socket.reply(request, "{}")
            removing.await()
            assertEquals(id, removed.last())
            assertTrue(removedStates.last().allThreads.none { it.id == id })
            assertTrue(ui.value.allThreads.none { it.id == id })
        }
        assertEquals(2, removed.size)
        assertTrue(observed.isEmpty()) // A local acknowledgement is not a live server event.
    }

    @Test
    fun removalRespectsPluginSendLocksEvenForAnOffscreenThread() = withSession {
        connect()
        session.select(CodexAction.ThreadSelected("front"))
        lockedThreads += listOf("front", "worker")
        for (id in listOf("front", "worker")) {
            assertTrue(runCatching { session.removeThread(id, ThreadOperation.ARCHIVE) }.isFailure)
        }
        assertEquals("front", ui.value.threadId)
        assertTrue(removed.isEmpty())
        lockedThreads.clear()
        val removing = session.scope.async { session.removeThread("worker", ThreadOperation.ARCHIVE) }
        val request = socket.request("thread/archive")
        socket.reply(request, "{}")
        removing.await()
        assertEquals(listOf("worker"), removed)
    }

    @Test
    fun resumeReconcilesOnlyItsOwnTrafficAndPublishesTheAuthoritativeSelection() = withSession {
        connect()
        session.select(CodexAction.ThreadSelected("front"))
        val resuming = session.scope.async { session.resume("opening") }
        val resume = socket.request("thread/resume")
        socket.reply(resume, """{"thread":{"id":"opening"},"model":"worker","reasoningEffort":"high"}""")
        val history = socket.request("thread/turns/list")
        notification("item/agentMessage/delta",
            """{"threadId":"opening","turnId":"r","itemId":"i","delta":"lo"}""")
        notification("account/updated", "{}")
        notification("turn/completed", """{"threadId":"worker","turn":{"id":"w"}}""")
        assertEquals("worker", live.receive().threadId) // Queue barrier for the opening traffic.
        assertEquals(listOf("worker"), observed.map { it.threadId })
        assertTrue(pageEvents.isEmpty())
        assertEquals("front", ui.value.threadId)
        socket.reply(history, """{"data":[{"id":"r","status":"inProgress","items":[
            {"id":"i","type":"agentMessage","text":"hel"}]}]}""")
        resuming.await()
        assertEquals("hello", ui.value.lastAgentText)
        assertEquals("opening", recent[endpoint])
        assertEquals(ui.value, selected.last())
        assertEquals("hello", selected.last().lastAgentText)
        assertEquals(1, observed.size)
        assertTrue(created.isEmpty())
        notification("turn/completed", """{"threadId":"opening","turn":{"id":"r"}}""")
        assertEquals("opening", live.receive().threadId)
        assertEquals("opening", pageEvents.single().threadId)
    }

    @Test
    fun invalidationRunsBeforeSocketChildrenAreCancelled() = withSession {
        connect()
        var invalidationsAtCancellation = 0
        val child = session.scope.launch {
            try {
                awaitCancellation()
            } finally {
                invalidationsAtCancellation = invalidated.size
            }
        }
        yield()
        session.disconnect()
        child.join()
        assertEquals(listOf(ConnectionStatus.CONNECTED), invalidated)
        assertEquals(1, invalidationsAtCancellation)
        assertEquals(ConnectionStatus.DISCONNECTED, ui.value.connection)
    }

    @Test
    fun invalidationCannotLoseAnUncertainPluginSendOnDisconnectOrRemoteClose() = withSession {
        connect()
        uncertainOnInvalidate = true
        session.disconnect()
        assertTrue(ui.value.deliveryUncertain)
        connect()
        ui.value = ui.value.copy(deliveryUncertain = false)
        socket.peer.close(1000, "offline fixture")
        ui.first { it.connection == ConnectionStatus.RECONNECTING }
        assertTrue(ui.value.deliveryUncertain)
    }

    @Test
    fun sendAcknowledgementUpdatesItsSessionEvenIfThePageHasChanged() = withSession {
        connect()
        session.select(CodexAction.ThreadSelected("A"))
        val sending = session.scope.async { session.send("hello") {} }
        val request = socket.request("turn/start")
        session.select(CodexAction.ThreadSelected("B"))
        socket.reply(request, """{"turn":{"id":"turn-A"}}""")
        sending.await()
        assertEquals(listOf(CodexAction.TurnSelected("turn-A", "A")), sent)
        assertEquals("B", ui.value.threadId)
        assertFalse(ui.value.busy)
    }

    @Test
    fun remoteCloseInvalidatesTheConnectionBeforeEnteringRetryState() = withSession {
        connect()
        socket.peer.close(1000, "offline fixture")
        ui.first { it.connection == ConnectionStatus.RECONNECTING }
        assertEquals(listOf(ConnectionStatus.CONNECTED), invalidated)
        assertTrue(observed.isEmpty())
    }

    private fun withSession(test: suspend Fixture.() -> Unit) = runBlocking {
        val job = Job()
        val fixture = Fixture(CoroutineScope(coroutineContext + job))
        try {
            withTimeout(10_000) { fixture.test() }
        } finally {
            fixture.session.disconnect()
            job.cancelAndJoin()
            fixture.client.close()
            fixture.server.shutdown()
        }
    }

    private class Fixture(owner: CoroutineScope) {
        val server = MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        val endpoint = "ws://127.0.0.1:${server.port}"
        val client = CodexWebSocketClient()
        val ui = MutableStateFlow(ConversationState())
        val socket = FixtureSocket()
        val recent = mutableMapOf<String, String>()
        val savedChoices = mutableMapOf<String, ThreadChoice?>()
        val observed = mutableListOf<CodexEvent>()
        val observedStates = mutableListOf<ConversationState>()
        val live = Channel<CodexEvent>(Channel.UNLIMITED)
        val pageEvents = mutableListOf<CodexEvent>()
        val selected = mutableListOf<ConversationState>()
        val created = mutableListOf<CodexAction.ThreadSelected>()
        val removed = mutableListOf<String>()
        val removedStates = mutableListOf<ConversationState>()
        val invalidated = mutableListOf<ConnectionStatus>()
        val lockedThreads = mutableSetOf<String>()
        val sent = mutableListOf<CodexAction.TurnSelected>()
        var uncertainOnInvalidate = false
        val session = ConnectionSession(
            owner, client, ui,
            recentThread = { recent[it] },
            saveThread = { url, id -> if (id == null) recent.remove(url) else recent[url] = id },
            onReady = {},
            onEvent = { pageEvents += it },
            backoff = { 60_000 },
            saveChoice = { _, id, choice -> savedChoices[id] = choice },
            onSessionEvent = {
                observed += it
                observedStates += ui.value
                live.trySend(it)
            },
            onInvalidated = {
                invalidated += ui.value.connection
                if (uncertainOnInvalidate) ui.value = ui.value.copy(deliveryUncertain = true)
            },
            onSelected = { selected += it },
            onCreated = { created += it },
            onRemoved = { removed += it; removedStates += ui.value },
            isThreadInFlight = { it in lockedThreads },
            onTurnSelected = { sent += it },
        )

        suspend fun connect() {
            server.enqueue(MockResponse().withWebSocketUpgrade(socket))
            session.connect(endpoint, null)
            ui.first { it.connection == ConnectionStatus.CONNECTED }
            ui.value = ui.value.copy(models = listOf(
                ModelOption("front"), ModelOption("worker", supportedEfforts = listOf("high")),
            ))
        }

        fun notification(method: String, params: String) {
            assertTrue(socket.peer.send("""{"method":"$method","params":$params}"""))
        }
    }

    private class FixtureSocket : WebSocketListener() {
        lateinit var peer: WebSocket
        private val frames = Channel<JsonObject>(Channel.UNLIMITED)

        override fun onMessage(webSocket: WebSocket, text: String) {
            peer = webSocket
            val frame = Json.parseToJsonElement(text).jsonObject
            frames.trySend(frame)
            if (frame["method"] == JsonPrimitive("initialize")) {
                reply(frame, """{"userAgent":"offline-test","codexHome":"/fixture",
                    "platformFamily":"unix","platformOs":"linux"}""")
            }
        }

        suspend fun request(method: String): JsonObject {
            while (true) {
                val frame = frames.receive()
                if (frame["method"] == JsonPrimitive(method)) return frame
            }
        }

        fun reply(request: JsonObject, result: String) {
            assertTrue(peer.send("""{"id":${request.getValue("id")},"result":$result}"""))
        }
    }
}
