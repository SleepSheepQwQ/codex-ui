package dev.codexui.transport

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.state.ChatApi
import dev.codexui.state.CodexReducer
import dev.codexui.state.ThreadSync
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.WebSocketListener
import okhttp3.WebSocket
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class CodexWebSocketClientTest {
    private lateinit var server: MockWebServer
    private lateinit var listener: RecordingListener
    private val client = CodexWebSocketClient()
    private val endpoint get() = "ws://127.0.0.1:${server.port}"

    @Before
    fun setUp() {
        server = MockWebServer()
        listener = RecordingListener()
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
    }

    private suspend fun open(token: String? = null) {
        server.enqueue(MockResponse().withWebSocketUpgrade(listener))
        client.connect(endpoint, token)
        withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Opened>() }
        assertEquals(SocketState.OPEN, client.state.value)
    }

    @After
    fun tearDown() {
        client.close()
        server.shutdown()
    }

    @Test
    fun acceptsOnlyLocalListenersWithoutCredentialsOrBridgePaths() {
        assertEquals(AppServerEndpoint.DEFAULT, AppServerEndpoint.request("", null).first)
        assertEquals(endpoint, AppServerEndpoint.request("127.0.0.1:${server.port}/", null).first)
        assertEquals("ws://[::1]:8787", AppServerEndpoint.request("ws://[::1]:8787", null).first)
        for (url in listOf(
            "wss://example.test", "ws://localhost.example.test", "ws://0.0.0.0",
            "http://localhost", "$endpoint/ws", "$endpoint?token=secret", "$endpoint/#secret",
            "ws://user:secret@127.0.0.1:8787", "ws://127.0.0.1:65536",
        )) {
            val error = runCatching { client.connect(url, "secret") }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertFalse(error.toString().contains("secret"))
        }
        val badHeader = runCatching { client.connect(endpoint, "secret\ninvalid") }.exceptionOrNull()
        assertTrue(badHeader is IllegalArgumentException)
        assertFalse(badHeader.toString().contains("secret"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun distinguishesNumericAndStringRequestIds() {
        assertFalse(JsonPrimitive(1).requestKey() == JsonPrimitive("1").requestKey())
        assertEquals("n:1", JsonPrimitive(1).requestKey())
        assertEquals("s:1", JsonPrimitive("1").requestKey())
    }

    @Test
    fun suggestsExplicitMigrationForLegacyBridgeAddresses() {
        assertEquals(
            "ws://127.0.0.1:8787",
            AppServerEndpoint.migration("http://127.0.0.1:8787"),
        )
        assertEquals(
            "ws://127.0.0.1:8787",
            AppServerEndpoint.migration("ws://127.0.0.1:8787/ws"),
        )
        assertEquals(
            null,
            AppServerEndpoint.migration("ws://127.0.0.1:8787"),
        )
    }

    @Test
    fun sendsBearerTokenOnlyAsHandshakeHeader() = runBlocking {
        open("secret-token")
        val request = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("Bearer secret-token", request?.getHeader("Authorization"))
        assertFalse(request?.requestUrl.toString().contains("secret-token"))
        client.call("initialize", sample("initialize").getValue("params").jsonObject, 5_000)
        assertFalse(listener.hasFrame { "secret-token" in it })
        assertEquals(SocketState.READY, client.state.value)
    }

    @Test
    fun refusesUnauthorizedAndRedirectWithoutRetry() = runBlocking {
        for (code in listOf(401, 403, 302)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", "http://127.0.0.1:${server.port}/next"))
            client.connect(endpoint, "private-token")
            val closed = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Closed>() }
            assertTrue(closed.reason.contains("$code"))
            assertFalse(closed.reason.contains("private-token"))
            assertEquals(SocketState.ERROR, client.state.value)
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertEquals("Bearer private-token", request?.getHeader("Authorization"))
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun performsOneHandshakeThenAllowsCallsAndServerRequests() = runBlocking {
        open()
        val http = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/", http.path)
        assertNull(http.getHeader("Authorization"))
        val initialize = client.call(
            "initialize",
            sample("initialize").getValue("params").jsonObject,
            timeoutMs = 5_000,
        )
        assertEquals(sample("success")["result"], initialize)
        assertEquals(SocketState.READY, client.state.value)

        val request = withTimeout(5_000) {
            client.messages.firstOfType<CodexMessage.Request>()
        }
        assertEquals(JsonPrimitive(0), request.id)
        assertTrue(client.respond(request.id, buildJsonObject { put("decision", "decline") }))

        val result = client.call("thread/list", buildJsonObject { put("limit", 1) }, 5_000)
        assertEquals(sample("listed")["result"], result)
        assertTrue(runCatching { client.call("initialize", timeoutMs = 500) }.isFailure)
        assertEquals(listOf(sample("initialize"), sample("initialized"),
            Json.parseToJsonElement("""{"id":0,"result":{"decision":"decline"}}"""), sample("list")),
            listener.snapshot())
        val delta = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Notification>() }
        assertEquals("item/agentMessage/delta", delta.method)
        assertEquals(sample("delta")["params"], delta.params)
    }

    @Test
    fun malformedFramesNeverBecomeSuccessfulResponses() {
        for (raw in listOf(
            "invalid", "[]", """{"id":1}""", """{"id":1,"error":"bad"}""",
            """{"id":1,"error":null,"result":{}}""", """{"id":1,"error":{"message":"bad"}}""",
            """{"id":1,"method":"mixed","result":{}}""", """{"method":42}""",
            """{"method":"bad","params":[]}""", """{"id":{},"method":"bad"}""",
            """{"id":null,"method":"bad"}""", """{"id":true,"result":{}}""",
        )) assertTrue(raw, Json.decodeFrame(raw) is CodexMessage.ProtocolError)
    }

    @Test
    fun rejectsBusinessCallBeforeInitialize() = runBlocking {
        open()
        val failure = runCatching { client.call("thread/list") }
        assertTrue(failure.isFailure)
        assertFalse(client.respond(JsonPrimitive(0)))
        assertTrue(listener.snapshot().isEmpty())
    }

    @Test
    fun clearsInitializeWhenResponseTimesOut() = runBlocking {
        listener.initializeReply = null
        open()
        val init = async { runCatching { client.call("initialize", timeoutMs = 750) } }
        withTimeout(5_000) { client.state.first { it == SocketState.INITIALIZING } }
        assertTrue(runCatching { client.call("turn/start") }.isFailure)
        assertTrue(runCatching { client.call("initialize") }.isFailure)
        assertTrue(init.await().exceptionOrNull() is TimeoutCancellationException)
        assertEquals(SocketState.ERROR, client.state.value)
        assertEquals(1, listener.snapshot().size)
        assertTrue(runCatching { client.call("initialize") }.isFailure)
    }

    @Test
    fun initializationRejectionPreservesStructuredErrorAndClosesSocket() = runBlocking {
        listener.initializeReply = sample("error").toString()
        open()
        val failure = runCatching { client.call("initialize", timeoutMs = 5_000) }.exceptionOrNull()
        assertEquals(sample("error")["error"], (failure as RpcException).error)
        assertEquals(SocketState.ERROR, client.state.value)
        assertTrue(runCatching { client.call("thread/list") }.isFailure)
        assertEquals(1, listener.snapshot().size)
    }

    @Test
    fun malformedSuccessCannotOpenTheBarrier() = runBlocking {
        listener.initializeReply = """{"id":1,"result":{"status":"ok"}}"""
        open()
        assertTrue(runCatching { client.call("initialize", timeoutMs = 5_000) }.isFailure)
        assertEquals(SocketState.ERROR, client.state.value)
        assertEquals(1, listener.snapshot().size)
    }

    @Test
    fun detectsLegacyBridgeImmediately() = runBlocking {
        listener.initializeReply = """{"type":"bridge","state":"started"}"""
        open()
        val failure = runCatching { client.call("initialize", timeoutMs = 5_000) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("旧桥"))
        assertEquals(SocketState.ERROR, client.state.value)
    }

    private suspend fun readyForManualReplies() {
        listener.manual = true
        open()
        client.call("initialize", sample("initialize").getValue("params").jsonObject, 5_000)
        listener.frame(1)
    }

    private var chatIndex = 2 // initialize, initialized
    private suspend fun reply(name: String, body: String) {
        val frame = listener.frame(chatIndex++)
        assertEquals(sample("chat")[name], JsonObject(frame - "id"))
        assertTrue(listener.peer.send("""{"id":${frame.getValue("id")},"result":$body}"""))
    }

    @Test
    fun directChatUsesPinnedFramesAndKeepsLiveUpdatesDuringResume() = runBlocking {
        readyForManualReplies()
        val chat = ChatApi(client::call)
        suspend fun notification(): CodexEvent {
            val note = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Notification>() }
            return CodexEvent(note.method, note.params)
        }

        val models = async { chat.models() }
        reply("models", """{"data":[{"id":"alias","model":"m","isDefault":true,
            "supportedReasoningEfforts":[{"reasoningEffort":"high"}],"defaultReasoningEffort":"high"}]}""")
        val initial = CodexReducer.reduce(ConversationState(cwd = "/example"), CodexAction.ModelsLoaded(models.await()))
        val threads = async { chat.threads("p2") }
        reply("threads", """{"data":[{"id":"t","cwd":"/example"}]}""")
        val id = threads.await().threads.single().id

        val preview = async { chat.open(id, preview = true) }
        reply("preview", """{"thread":{"id":"t"}}""")
        reply("recent", sample("historyPage").toString())
        assertEquals(2, preview.await().turns.size)
        assertNull(initial.threadId)

        val sync = ThreadSync(id)
        val resume = async { chat.open(id, preview = false) }
        reply("resume", """{"thread":{"id":"t","cwd":"/example"},"model":"m","turnsBackwardsCursor":"anchor"}""")
        listener.frame(chatIndex)
        listener.peer.send("""{"method":"item/agentMessage/delta","params":{"threadId":"t","turnId":"r","itemId":"i","delta":"lo"}}""")
        sync.record(notification())
        reply("history", sample("historyPage").toString())
        val active = sync.restore(initial, resume.await())
        assertEquals(listOf("previous", "hello"), active.items.values.map { it.text })
        assertNull(active.knownTurnCount)
        val older = async { chat.history(id, active.historyCursor) }
        reply("older", """{"data":[{"id":"old","status":"completed","itemsView":"notLoaded","items":[]}]}""")
        reply("entries", """{"data":[{"turnId":"old","item":{"id":"u","type":"userMessage","content":[]}}]}""")
        val page = older.await()
        val hydrated = CodexReducer.reduce(active, CodexAction.OlderTurns(id, "older", page.rows, page.next))
        assertEquals(2, hydrated.knownTurnCount)
        assertEquals(listOf("u", "i", "i"), hydrated.items.values.map { it.id })
        listener.peer.send(sample("completed").toString())
        val done = CodexReducer.reduce(hydrated, CodexAction.Notification(notification()))
        assertEquals("hello!", done.lastAgentText)
        assertEquals(3, done.knownTurnCount)
        assertFalse(done.busy)
    }

    @Test
    fun directTurnCommandsMatchTheSchemaAndKeepTheSameTarget() = runBlocking {
        readyForManualReplies()
        val chat = ChatApi(client::call)
        val initial = ConversationState(model = "m", effort = "high", cwd = "/example")
        val create = async { chat.start(initial) }
        reply("create", """{"thread":{"id":"t"},"model":"m","reasoningEffort":"high"}""")
        val selected = CodexReducer.reduce(initial, create.await())
        val send = async { chat.send(selected, "hello") }
        reply("send", """{"turn":{"id":"r","status":"inProgress","items":[]}}""")
        val started = CodexReducer.reduce(selected, send.await())
        val steer = async { chat.send(started, "more") }
        reply("steer", """{"turnId":"r"}""")
        assertEquals(started, CodexReducer.reduce(started, steer.await()))
        val interrupt = async { chat.interrupt(started) }
        reply("interrupt", "{}")
        interrupt.await()
        assertTrue(started.busy) // The acknowledgement alone isn't the terminal event.
    }

    @Test
    fun handlesOutOfOrderResultsAndSameIdServerRequests() = runBlocking {
        readyForManualReplies()
        val first = async { client.call("thread/list", timeoutMs = 5_000) }
        val a = listener.frame(2).getValue("id")
        val second = async { client.call("model/list", timeoutMs = 5_000) }
        val b = listener.frame(3).getValue("id")
        val ws = listener.peer
        ws.send("""{"id":$a,"method":"item/tool/requestUserInput","params":{}}""")
        ws.send("""{"id":"$a","method":"item/tool/requestUserInput","params":{}}""")
        ws.send("""{"id":$b,"result":"models"}""")
        assertEquals(JsonPrimitive("models"), second.await())
        assertFalse(first.isCompleted)
        for (expected in listOf(a, JsonPrimitive(a.toString()))) {
            val request = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Request>() }
            assertEquals(expected, request.id)
            assertTrue(client.respond(request.id, buildJsonObject {}))
        }
        assertEquals(a, listener.frame(4)["id"])
        assertEquals(JsonPrimitive(a.toString()), listener.frame(5)["id"])
        ws.send("""{"id":$a,"result":"threads"}""")
        assertEquals(JsonPrimitive("threads"), first.await())
    }

    @Test
    fun ignoresLateResultsAfterTimeoutAndCancellation() = runBlocking {
        readyForManualReplies()
        val timeout = runCatching { client.call("thread/list", timeoutMs = 100) }.exceptionOrNull()
        assertTrue(timeout is TimeoutCancellationException)
        val a = listener.frame(2).getValue("id")
        val cancelled = async { client.call("model/list", timeoutMs = 5_000) }
        val b = listener.frame(3).getValue("id")
        cancelled.cancelAndJoin()
        val next = async { client.call("thread/list", timeoutMs = 5_000) }
        val c = listener.frame(4).getValue("id")
        val ws = listener.peer
        ws.send("""{"id":$a,"result":"late"}""")
        ws.send("""{"id":$b,"result":"cancelled"}""")
        ws.send("""{"id":$c,"result":"current"}""")
        ws.send(sample("delta").toString())
        assertEquals(JsonPrimitive("current"), next.await())
        assertTrue(withTimeout(5_000) { client.messages.first() } is CodexMessage.Notification)
    }

    @Test
    fun backendCloseFailsPendingAndDoesNotExposeTheCloseReason() = runBlocking {
        readyForManualReplies()
        val pending = async { runCatching { client.call("thread/list", timeoutMs = 5_000) } }
        listener.frame(2)
        listener.peer.close(1000, "untrusted-content")
        val closed = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Closed>() }
        assertFalse(closed.reason.contains("untrusted-content"))
        assertEquals(SocketState.DISCONNECTED, client.state.value)
        assertTrue(pending.await().exceptionOrNull() is IllegalStateException)
        assertFalse(client.respond(JsonPrimitive(0)))
    }

    @Test
    fun replacementFailsPendingAndRequiresAnotherHandshake() = runBlocking {
        readyForManualReplies()
        val pending = async { runCatching { client.call("thread/list", timeoutMs = 5_000) } }
        listener.frame(2)
        listener = RecordingListener()
        open()
        assertTrue(pending.await().exceptionOrNull() is IllegalStateException)
        assertFalse(client.respond(JsonPrimitive(1)))
        assertTrue(runCatching { client.call("thread/list") }.isFailure)
        client.disconnect()
        assertEquals(SocketState.DISCONNECTED, client.state.value)
        assertTrue(listener.snapshot().isEmpty())
    }

    private class RecordingListener : WebSocketListener() {
        private val frames = mutableListOf<String>()
        lateinit var peer: WebSocket
        var manual = false
        var initializeReply: String? = sample("success").toString()
        fun snapshot() = synchronized(frames) { frames.map { Json.parseToJsonElement(it).jsonObject } }

        suspend fun frame(index: Int): JsonObject = withTimeout(5_000) {
            while (synchronized(frames) { frames.size <= index }) delay(5)
            snapshot()[index]
        }

        fun hasFrame(predicate: (String) -> Boolean): Boolean =
            synchronized(frames) { frames.any(predicate) }

        override fun onMessage(webSocket: WebSocket, text: String) {
            peer = webSocket
            synchronized(frames) { frames += text }
            val obj = Json.parseToJsonElement(text).jsonObject
            if (manual && obj["method"] != JsonPrimitive("initialize")) return
            when (obj["method"]?.toString()?.trim('"')) {
                "initialize" -> {
                    val reply = initializeReply ?: return
                    webSocket.send("""{"id":"1","result":{"ignored":true}}""")
                    webSocket.send(reply)
                }
                "initialized" -> {
                    webSocket.send(sample("approval").toString())
                    webSocket.send(sample("delta").toString())
                }
                "thread/list" -> {
                    webSocket.send(sample("listed").toString())
                }
            }
        }

        override fun onMessage(webSocket: okhttp3.WebSocket, bytes: ByteString) {
            onMessage(webSocket, bytes.utf8())
        }
    }
}

private val samples = checkNotNull(CodexWebSocketClientTest::class.java.getResource("/app-server-0.178.0.json"))
    .openStream().bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
private fun sample(name: String): JsonObject = samples.getValue(name).jsonObject

private suspend inline fun <reified T : CodexMessage> kotlinx.coroutines.flow.Flow<CodexMessage>.firstOfType(): T =
    first { it is T } as T
