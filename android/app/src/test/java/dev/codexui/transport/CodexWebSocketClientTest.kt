package dev.codexui.transport

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.ServerRequest
import dev.codexui.domain.canApprove
import dev.codexui.state.ChatApi
import dev.codexui.state.CodexReducer
import dev.codexui.state.ConnectionSession
import dev.codexui.state.ThreadSync
import dev.codexui.state.retryDelayMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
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
        assertEquals(JsonPrimitive(0), request.value.id)
        assertTrue(client.decide(request.value, false))

        val result = client.call("thread/list", buildJsonObject { put("limit", 1) }, 5_000)
        assertEquals(sample("listed")["result"], result)
        assertTrue(runCatching { client.call("initialize", timeoutMs = 500) }.isFailure)
        assertEquals(listOf(sample("initialize"), sample("initialized"),
            sample("commandDeclined"), sample("list")),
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
        assertFalse(client.decide(sampleRequest("approval"), true))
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

    private suspend fun nextRequest(): ServerRequest = withTimeout(5_000) {
        client.messages.firstOfType<CodexMessage.Request>().value
    }

    @Test
    fun mailboxReleasesTextBudgetOnReceiveAndReplacement() = runBlocking {
        val mailbox = SocketMailbox(maxEntries = 3, maxChars = 10)
        val entry = SocketMailbox.Entry(1, CodexMessage.Opened("a"), 5)
        assertTrue(mailbox.offer(entry))
        assertTrue(mailbox.offer(entry))
        assertFalse(mailbox.offer(entry.copy(chars = 1)))
        assertEquals(entry, mailbox.entries.first())
        assertTrue(mailbox.offer(entry))
        mailbox.reset()
        val fresh = entry.copy(source = 2, chars = 10)
        assertTrue(mailbox.offer(fresh))
        mailbox.close()
        assertEquals(listOf(fresh), mailbox.entries.toList())
    }

    @Test
    fun stalledCollectorDoesNotBlockRpcOrLoseNotificationsAndApprovals() = runBlocking {
        readyForManualReplies()
        val rpc = async { client.call("model/list", timeoutMs = 5_000) }
        val id = listener.frame(2).getValue("id")
        val peer = listener.peer
        repeat(600) { n ->
            if (n == 250) peer.send(sample("approval").toString())
            peer.send(sample("delta").withParams("""{"delta":"$n"}""").toString())
        }
        peer.send("""{"id":$id,"result":"ok"}""")
        // Intentionally do not start collecting until the RPC returns. A
        // blocking send to the old buffered channel times out here.
        assertEquals(JsonPrimitive("ok"), rpc.await())
        val burst = withTimeout(5_000) { client.messages.take(601).toList() }
        val request = (burst[250] as CodexMessage.Request).value
        assertEquals((0 until 600).map { JsonPrimitive(it.toString()) },
            burst.filterIsInstance<CodexMessage.Notification>().map { it.params["delta"] })
        assertTrue(client.decide(request, false))
        assertEquals(request.id, listener.frame(3)["id"])
    }

    @Test
    fun overflowFailsPendingCallAndNextConnectionStartsWithAnEmptyQueue() = runBlocking {
        readyForManualReplies()
        val rpc = async { runCatching { client.call("model/list", timeoutMs = 5_000) } }
        listener.frame(2)
        val delta = sample("delta").toString()
        repeat(2049) { listener.peer.send(delta) }
        assertTrue(rpc.await().exceptionOrNull() is SocketClosedException)
        val closed = withTimeout(5_000) { client.messages.first() } as CodexMessage.Closed
        assertTrue(closed.retryable)
        assertTrue(closed.reason.contains("积压"))
        assertEquals(SocketState.ERROR, client.state.value)

        val next = enqueueSocket(initializeId = 3)
        client.connect(endpoint)
        assertTrue(withTimeout(5_000) { client.messages.first() } is CodexMessage.Opened)
        client.call("initialize", timeoutMs = 5_000)
        next.frame(1)
        next.peer.send(sample("approval").toString())
        assertTrue(withTimeout(5_000) { client.messages.first() } is CodexMessage.Request)
    }

    @Test
    fun oneTimeApprovalsRequireTheCurrentPatchAndOriginalTypedId() = runBlocking {
        readyForManualReplies()
        val peer = listener.peer
        peer.send(sample("approval").toString())
        peer.send(sample("fileStarted").toString())
        peer.send(sample("fileApproval").toString())
        val command = nextRequest()
        val initial = nextRequest()
        assertEquals("/example/a.txt", initial.changes.single().path)
        peer.send(sample("fileUpdated").toString())
        val revised = nextRequest()
        assertEquals("/example/b.txt", revised.changes.single().target)
        assertFalse(client.decide(initial, true))
        assertTrue(client.decide(revised, true))
        assertFalse(client.decide(revised, false))
        assertTrue(client.decide(command, true))
        assertFalse(client.decide(command, true))
        assertEquals(sample("fileAccepted"), listener.frame(2))
        assertEquals(sample("commandAccepted"), listener.frame(3))
    }

    @Test
    fun missingPatchCannotBeAcceptedAndDuplicatesDoNotReopen() = runBlocking {
        readyForManualReplies()
        val peer = listener.peer
        peer.send(sample("fileApproval").toString())
        peer.send(sample("fileApproval").toString())
        val request = nextRequest()
        assertFalse(request.canApprove)
        assertFalse(client.decide(request, true))
        assertTrue(client.decide(request, false))
        assertEquals(sample("fileDeclined"), listener.frame(2))
        peer.send(sample("fileApproval").toString())
        peer.send(sample("approval").toString())
        assertEquals(JsonPrimitive(0), nextRequest().id)
    }

    @Test
    fun anotherClientResolvingARequestInvalidatesTheDialogBeforeUiDispatch() = runBlocking {
        readyForManualReplies()
        val peer = listener.peer
        peer.send(sample("approval").toString())
        peer.send(sample("fileStarted").toString())
        peer.send(sample("fileApproval").toString())
        val numeric = nextRequest()
        val string = nextRequest()
        assertTrue(string.canApprove)
        val pending = CodexReducer.reduce(ConversationState(threadId = "other"), CodexAction.RequestReceived(string))
        peer.send(sample("resolved").toString())
        val note = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Notification>() }
        assertFalse(client.decide(string, true))
        val resolved = CodexReducer.reduce(pending, CodexAction.Notification(CodexEvent(note.method, note.params)))
        assertTrue(resolved.requests.isEmpty())
        assertTrue(client.decide(numeric, false))
        assertEquals(sample("commandDeclined"), listener.frame(2))
    }

    @Test
    fun endingATurnInvalidatesOnlyItsOwnPendingRequests() = runBlocking {
        readyForManualReplies()
        val peer = listener.peer
        peer.send(sample("approval").toString())
        peer.send(sample("questions").withParams("""{"threadId":"other"}""").toString())
        val command = nextRequest()
        val form = nextRequest()
        peer.send(sample("completed").toString())
        val expired = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.RequestExpired>() }
        assertEquals(command.id, expired.id)
        assertFalse(client.decide(command, true))
        assertTrue(client.answer(form, mapOf("choice" to "B", "notes" to "custom")))
        assertEquals(sample("answered"), listener.frame(2))
    }

    @Test
    fun removingAThreadInvalidatesOnlyItsOwnApprovalsBeforeUiDispatch() = runBlocking {
        readyForManualReplies()
        val peer = listener.peer
        peer.send(sample("approval").toString())
        peer.send(sample("questions").withParams("""{"threadId":"other"}""").toString())
        val stale = nextRequest()
        val form = nextRequest()
        peer.send(sample("deleted").toString())
        val expired = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.RequestExpired>() }
        assertEquals(stale.id, expired.id)
        assertFalse(client.decide(stale, true))
        assertTrue(client.answer(form, mapOf("choice" to "B", "notes" to "custom")))
        assertEquals(sample("answered"), listener.frame(2))
    }

    @Test
    fun conflictingRequestsNeverAuthorizeEitherAction() = runBlocking {
        readyForManualReplies()
        listener.peer.send(sample("approval").toString())
        val old = nextRequest()
        listener.peer.send(sample("approval").withParams("""{"command":"other"}""").toString())
        withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Closed>() }
        assertFalse(client.decide(old, true))
        assertEquals(2, listener.snapshot().size)
    }

    @Test
    fun aReusedIdOnANewSocketCannotAcceptAnOldDialogOrPatch() = runBlocking {
        readyForManualReplies()
        listener.peer.send(sample("fileStarted").toString())
        listener.peer.send(sample("fileApproval").toString())
        val old = nextRequest()
        assertTrue(old.canApprove)
        listener = RecordingListener().apply {
            initializeReply = JsonObject(sample("success") + ("id" to JsonPrimitive(2))).toString()
        }
        readyForManualReplies()
        listener.peer.send(sample("fileApproval").toString())
        val current = nextRequest()
        assertFalse(current.canApprove)
        assertFalse(client.decide(old, true))
        assertFalse(client.decide(old, false))
        assertTrue(client.decide(current, false))
        assertEquals(sample("fileDeclined"), listener.frame(2))
    }

    @Test
    fun repliesToAllQuestionsOnceWithoutEchoingAnswersIntoConversation() = runBlocking {
        readyForManualReplies()
        listener.peer.send(sample("questions").toString())
        val request = nextRequest()
        val answers = mapOf("choice" to "B", "notes" to "custom")
        assertFalse(client.decide(request, true))
        assertFalse(client.answer(request, mapOf("choice" to "A")))
        assertFalse(client.answer(request, answers + ("choice" to "not offered")))
        assertTrue(client.answer(request, answers))
        assertFalse(client.answer(request, answers))
        assertEquals(sample("answered"), listener.frame(2))
        listener.peer.send(sample("delta").toString())
        val event = withTimeout(5_000) { client.messages.first() } as CodexMessage.Notification
        assertEquals("item/agentMessage/delta", event.method)
        assertFalse(request.params.toString().contains("custom"))
    }

    @Test
    fun automaticallyRejectsUnknownMethodsAndInvalidFormsWithoutEchoingInput() = runBlocking {
        readyForManualReplies()
        val peer = listener.peer
        peer.send("""{"id":0,"method":"unknown","params":{"value":"not-for-logs"}}""")
        peer.send("""{"id":"0","method":"item/tool/requestUserInput","params":{"questions":[]}}""")
        peer.send(sample("questions").toString())
        assertEquals(JsonPrimitive("form"), nextRequest().id)
        for ((index, code) in listOf(-32601, -32602).withIndex()) {
            val frame = listener.frame(index + 2)
            assertEquals(if (index == 0) JsonPrimitive(0) else JsonPrimitive("0"), frame["id"])
            assertEquals(JsonPrimitive(code), frame.getValue("error").jsonObject["code"])
            assertFalse("result" in frame || "not-for-logs" in frame.toString())
        }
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
    fun threadActionsUseOnlyThePinnedThreadId() = runBlocking {
        readyForManualReplies()
        val chat = ChatApi(client::call)
        for (op in ThreadOperation.values()) {
            val request = async { chat.removeThread("t", op) }
            reply(op.name.lowercase(), "{}")
            request.await()
        }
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
        ws.send(JsonObject(sample("approval") + ("id" to a)).toString())
        ws.send(JsonObject(sample("approval") + ("id" to JsonPrimitive(a.toString()))).toString())
        ws.send("""{"id":$b,"result":"models"}""")
        assertEquals(JsonPrimitive("models"), second.await())
        assertFalse(first.isCompleted)
        for (expected in listOf(a, JsonPrimitive(a.toString()))) {
            val request = withTimeout(5_000) { client.messages.firstOfType<CodexMessage.Request>() }
            assertEquals(expected, request.value.id)
            assertTrue(client.decide(request.value, false))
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
        assertFalse(client.decide(sampleRequest("approval"), true))
    }

    @Test
    fun replacementFailsPendingAndRequiresAnotherHandshake() = runBlocking {
        readyForManualReplies()
        val pending = async { runCatching { client.call("thread/list", timeoutMs = 5_000) } }
        listener.frame(2)
        listener = RecordingListener()
        open()
        assertTrue(pending.await().exceptionOrNull() is IllegalStateException)
        assertFalse(client.decide(sampleRequest("approval"), true))
        assertTrue(runCatching { client.call("thread/list") }.isFailure)
        client.disconnect()
        assertEquals(SocketState.DISCONNECTED, client.state.value)
        assertTrue(listener.snapshot().isEmpty())
    }

    private val ui = MutableStateFlow(ConversationState())
    private val recent = mutableMapOf<String, String>()
    private val events = mutableListOf<CodexEvent>()
    private val retries = mutableListOf<Int>()

    private fun withSession(wait: Long = 10, test: suspend ConnectionSession.() -> Unit) = runBlocking {
        val job = Job()
        val session = ConnectionSession(
            CoroutineScope(coroutineContext + job), client, ui,
            recentThread = { recent[it] },
            saveThread = { url, id -> if (id == null) recent.remove(url) else recent[url] = id },
            onReady = {}, onEvent = { events.add(it) },
            backoff = { retries.add(it); wait },
        )
        try {
            withTimeout(10_000) { session.test() }
        } finally {
            session.disconnect()
            job.cancelAndJoin()
        }
    }

    private fun enqueueSocket(initializeId: Int = 1): RecordingListener {
        val peer = RecordingListener().apply {
            manual = true
            initializeReply = JsonObject(sample("success") + ("id" to JsonPrimitive(initializeId))).toString()
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        return peer
    }

    private suspend fun awaitStatus(expected: ConnectionStatus) = ui.first { it.connection == expected }

    @Test
    fun threadSnapshotCannotOvertakeABurstOrRestoreAnArchivedRow() = withSession {
        val socket = enqueueSocket()
        connect(endpoint, null)
        awaitStatus(ConnectionStatus.CONNECTED)
        select(CodexAction.ThreadSelected("other"))
        ui.value = ui.value.copy(threads = listOf(ThreadSummary("t")))
        val loading = scope.async { loadThreads(null) }
        val id = socket.frame(2).getValue("id")
        repeat(600) { n ->
            socket.peer.send(sample("delta").withParams("""{"threadId":"other","delta":"$n,"}""").toString())
        }
        socket.peer.send(sample("archived").toString())
        socket.peer.send("""{"id":$id,"result":{"data":[{"id":"t"},{"id":"other"}]}}""")
        loading.await()
        assertEquals(listOf("other"), ui.value.threads.map { it.id })
        assertEquals((0 until 600).map { JsonPrimitive("$it,") }, events.map { it.params["delta"] })
        assertEquals(events.takeLast(500), ui.value.events)
        assertEquals((0 until 600).joinToString(",", postfix = ","), ui.value.lastAgentText)
    }

    @Test
    fun pendingStartsAreScopedToTheNormalizedEndpoint() = withSession {
        val first = enqueueSocket()
        connect("$endpoint/", null)
        awaitStatus(ConnectionStatus.CONNECTED)
        for ((index, id) in listOf("A", "B").withIndex()) {
            val create = scope.async { start() }
            val request = first.frame(2 + index)
            assertEquals(JsonPrimitive("thread/start"), request["method"])
            assertTrue(ui.value.creatingThread)
            first.peer.send("""{"id":${request.getValue("id")},"result":{"thread":{"id":"$id"}}}""")
            assertEquals(id, create.await())
        }
        assertEquals(listOf("B", "A"), ui.value.newThreads.map { it.id })
        disconnect()
        // A different loopback port: inspect the initial state before handshake.
        val other = MockWebServer()
        try {
            other.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            other.enqueue(MockResponse().setResponseCode(403))
            connect("ws://127.0.0.1:${other.port}", null)
            awaitStatus(ConnectionStatus.ERROR)
            assertTrue(ui.value.newThreads.isEmpty())
        } finally {
            other.shutdown()
        }
        val second = enqueueSocket(initializeId = 4)
        connect(endpoint, null)
        val resume = second.frame(2)
        assertEquals(JsonPrimitive("B"), resume.getValue("params").jsonObject["threadId"])
        second.peer.send("""{"id":${resume.getValue("id")},"error":{"code":-32000,"message":"not indexed"}}""")
        val failed = awaitStatus(ConnectionStatus.CONNECTED)
        assertTrue(failed.resumeFailed)
        assertEquals(listOf("B", "A"), failed.newThreads.map { it.id })
        assertFalse(second.hasFrame { "thread/start" in it })
    }

    @Test
    fun failedInvalidOrAlreadyRemovedStartsNeverCreateRows() = withSession {
        val socket = enqueueSocket()
        connect(endpoint, null)
        awaitStatus(ConnectionStatus.CONNECTED)
        ui.value = ui.value.copy(threads = listOf(ThreadSummary("t")))
        val responses = listOf(
            """"error":{"code":-32000,"message":"busy"}""",
            """"result":{"thread":{"id":123}}""",
            """"result":{"thread":{"id":" "}}""",
            """"result":{"thread":{"id":"t"}}""",
        )
        for ((index, response) in responses.withIndex()) {
            val create = scope.async { runCatching { start() } }
            val request = socket.frame(2 + index)
            if (index == responses.lastIndex) {
                socket.peer.send(sample("deleted").toString())
                ui.first { it.threads.isEmpty() }
            }
            socket.peer.send("""{"id":${request.getValue("id")},$response}""")
            assertTrue(create.await().isFailure)
            assertTrue(ui.value.ready)
            assertTrue(ui.value.newThreads.isEmpty())
            assertNull(ui.value.threadId)
            assertNull(recent[endpoint])
        }
    }

    @Test
    fun deletionDuringRecoveryCannotRestoreHistoryOrRecentThread() = withSession {
        recent[endpoint] = "t"
        val socket = enqueueSocket()
        connect(endpoint, null)
        val resume = socket.frame(2)
        assertEquals(sample("chat")["resume"], JsonObject(resume - "id"))
        socket.peer.send("""{"id":${resume.getValue("id")},"result":{"thread":{"id":"t"}}}""")
        val page = socket.frame(3)
        assertEquals(JsonPrimitive("thread/turns/list"), page["method"])
        // Wait for the notification to cross the collector before sending the stale page.
        ui.value = ui.value.copy(threads = listOf(ThreadSummary("t")))
        socket.peer.send(sample("deleted").toString())
        ui.first { it.threads.isEmpty() }
        assertNull(recent[endpoint])
        socket.peer.send("""{"id":${page.getValue("id")},"result":${sample("historyPage")}}""")
        val restored = awaitStatus(ConnectionStatus.CONNECTED)
        assertNull(restored.threadId)
        assertNull(recent[endpoint])
        assertTrue(restored.items.isEmpty())
        assertTrue(restored.resumeFailed)
        assertFalse(restored.canSend)
        assertEquals(4, socket.snapshot().size)
    }

    @Test
    fun aLateListCannotUndoAnArchiveButANewRefreshCanShowTheThreadAgain() = withSession {
        val socket = enqueueSocket()
        connect(endpoint, null)
        awaitStatus(ConnectionStatus.CONNECTED)
        select(CodexAction.ThreadSelected("other"))
        ui.value = ui.value.copy(threads = listOf(ThreadSummary("t")))
        val loading = scope.launch { loadThreads(null) }
        val request = socket.frame(2)
        socket.peer.send(sample("archived").toString())
        ui.first { it.threads.isEmpty() }
        val rows = """{"data":[{"id":"t"},{"id":"other"}]}"""
        socket.peer.send("""{"id":${request.getValue("id")},"result":$rows}""")
        loading.join()
        assertEquals(listOf("other"), ui.value.threads.map { it.id })
        assertEquals("other", recent[endpoint])
        val refresh = scope.launch { loadThreads(null) }
        val next = socket.frame(3)
        socket.peer.send("""{"id":${next.getValue("id")},"result":$rows}""")
        refresh.join()
        assertEquals(listOf("t", "other"), ui.value.threads.map { it.id })
    }

    @Test
    fun rowChecksRespectCurrentMembershipLocksAndIndependentFailures() = withSession {
        val base = ConversationState(
            connection = ConnectionStatus.CONNECTED,
            newThreads = listOf(ThreadSummary("new")),
            threads = listOf(ThreadSummary("old")),
        )
        ui.value = base
        checkThreads(setOf("new", "old", "missing"))
        assertEquals(setOf("new", "old"), ui.value.checkedThreads)
        val failed = ui.value.copy(threadFailures = mapOf("new" to "retry", "old" to "busy"))
        for (locked in listOf(
            failed.copy(loadingThreads = true), failed.copy(batchRunning = true),
            failed.copy(submitting = true), failed.copy(connection = ConnectionStatus.ERROR),
        )) {
            ui.value = locked
            toggleThreadCheck("old")
            checkThreads(emptySet())
            assertEquals(locked, ui.value)
        }
        ui.value = failed
        toggleThreadCheck("old")
        assertEquals(setOf("new"), ui.value.checkedThreads)
        assertEquals(mapOf("new" to "retry"), ui.value.threadFailures)
        ui.value = CodexReducer.reduce(ui.value, CodexAction.ThreadsLoaded(listOf(ThreadSummary("new"))))
        toggleThreadCheck("old")
        assertEquals(setOf("new"), ui.value.checkedThreads)
        toggleThreadCheck("new")
        assertTrue(ui.value.checkedThreads.isEmpty() && ui.value.threadFailures.isEmpty())
        toggleThreadCheck("new")
        assertEquals(setOf("new"), ui.value.checkedThreads)
        assertTrue(ui.value.threadFailures.isEmpty())
        assertEquals(setOf("new", "old"), failed.checkedThreads)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun failedDeletionKeepsCurrentThreadAndOnlyRetriesAfterNewConfirmation() = withSession {
        val socket = enqueueSocket()
        connect(endpoint, null)
        awaitStatus(ConnectionStatus.CONNECTED)
        select(CodexAction.ThreadSelected("t"))
        ui.value = ui.value.copy(threads = listOf(ThreadSummary("other"), ThreadSummary("t")))
        val ids = setOf("t", "other")
        checkThreads(ids)
        var refreshes = 0
        repeat(2) { processChecked(ThreadOperation.DELETE, ids) { refreshes++ } }
        checkThreads(emptySet())
        val first = socket.frame(2)
        assertEquals(JsonPrimitive("other"), first.getValue("params").jsonObject["threadId"])
        assertEquals(ids, ui.value.checkedThreads)
        socket.peer.send("""{"id":${first.getValue("id")},"result":{}}""")
        val second = socket.frame(3)
        assertEquals(sample("chat")["delete"], JsonObject(second - "id"))
        socket.peer.send("""{"id":${second.getValue("id")},"error":{"code":-32000,"message":"busy"}}""")
        val failed = ui.first { !it.batchRunning }
        assertEquals(setOf("t"), failed.checkedThreads)
        assertEquals("删除失败：busy", failed.threadFailures["t"])
        assertEquals("t", failed.threadId)
        assertEquals("t", recent[endpoint])
        assertEquals(1, refreshes)
        processChecked(ThreadOperation.DELETE, ids) { refreshes++ }
        assertFalse(ui.value.batchRunning)
        processChecked(ThreadOperation.DELETE, setOf("t")) { refreshes++ }
        val retry = socket.frame(4)
        assertEquals(sample("chat")["delete"], JsonObject(retry - "id"))
        socket.peer.send("""{"id":${retry.getValue("id")},"result":{}}""")
        val done = ui.first { !it.batchRunning }
        assertTrue(done.checkedThreads.isEmpty() && done.threadFailures.isEmpty())
        assertNull(done.threadId)
        assertNull(recent[endpoint])
        assertEquals(2, refreshes)
        assertEquals(5, socket.snapshot().size)
    }

    @Test
    fun restartRestoresOnlyConfirmedThreadWithoutReplayingSendOrApproval() = withSession {
        val first = enqueueSocket()
        val second = enqueueSocket(initializeId = 3)
        connect(endpoint, "session-token")
        awaitStatus(ConnectionStatus.CONNECTED)
        select(CodexAction.ThreadSelected("t"))
        assertEquals(mapOf(endpoint to "t"), recent)
        first.frame(1)
        first.peer.send(sample("approval").toString())
        val stale = ui.first { it.requests.isNotEmpty() }.requests.single()
        var draft = "hello"
        scope.launch { send(draft) { draft = "" } }
        assertEquals(JsonPrimitive("turn/start"), first.frame(2)["method"])
        first.peer.close(1001, "restart")

        val resume = second.frame(2)
        assertEquals(JsonPrimitive("initialize"), second.frame(0)["method"])
        assertEquals(sample("initialized"), second.frame(1))
        assertEquals(sample("chat")["resume"], JsonObject(resume - "id"))
        assertEquals(ConnectionStatus.RESTORING, ui.value.connection)
        assertTrue(ui.value.requests.isEmpty())
        assertFalse(this@CodexWebSocketClientTest.client.decide(stale, true))
        second.peer.send("""{"id":${resume.getValue("id")},"result":{"thread":{"id":"t"},"turnsBackwardsCursor":"anchor"}}""")
        val history = second.frame(3)
        assertEquals(sample("chat")["history"], JsonObject(history - "id"))
        second.peer.send(sample("delta").withParams("""{"threadId":"unrelated"}""").toString())
        second.peer.send(sample("delta").withParams("""{"delta":"lo"}""").toString())
        // A request is a queue barrier: make sure both notifications were consumed during sync.
        second.peer.send(sample("approval").toString())
        val fresh = ui.first { it.requests.isNotEmpty() }.requests.single()
        assertFalse(this@CodexWebSocketClientTest.client.decide(stale, true))
        second.peer.send("""{"id":${history.getValue("id")},"result":${sample("historyPage")}}""")
        val restored = awaitStatus(ConnectionStatus.CONNECTED)
        assertEquals("hello", restored.lastAgentText)
        assertEquals("hello", draft)
        assertTrue(restored.deliveryUncertain)
        assertFalse(restored.canSend)
        assertTrue(events.isEmpty())
        assertEquals(listOf(0), retries)
        assertEquals(4, second.snapshot().size)
        assertTrue(this@CodexWebSocketClientTest.client.decide(fresh, false))
        assertEquals(sample("commandDeclined"), second.frame(4))
        confirmDeliveryChecked()
        assertTrue(ui.value.canSend)
        repeat(2) {
            assertEquals("Bearer session-token", server.takeRequest(2, TimeUnit.SECONDS)?.getHeader("Authorization"))
        }
        assertFalse(ui.value.toString().contains("session-token"))
    }

    @Test
    fun backgroundPausesRetriesAndExplicitDisconnectCancelsThem() = withSession(wait = 50) {
        val first = enqueueSocket()
        val next = enqueueSocket(initializeId = 2)
        connect(endpoint, null)
        awaitStatus(ConnectionStatus.CONNECTED)
        first.frame(1)
        setForeground(false)
        first.peer.close(1000, "stopped")
        awaitStatus(ConnectionStatus.RECONNECTING)
        delay(120)
        assertEquals(1, server.requestCount)
        assertTrue(retries.isEmpty())
        setForeground(true)
        setForeground(true)
        awaitStatus(ConnectionStatus.CONNECTED)
        next.frame(1)
        assertEquals(2, server.requestCount)
        next.peer.close(1000, "stopped")
        awaitStatus(ConnectionStatus.RECONNECTING)
        disconnect()
        setForeground(false)
        setForeground(true)
        delay(120)
        assertEquals(2, server.requestCount)
        assertEquals(ConnectionStatus.DISCONNECTED, ui.value.connection)
    }

    @Test
    fun unavailableBackendExhaustsBoundedRetries() = withSession {
        repeat(7) { server.enqueue(MockResponse().setResponseCode(503)) }
        connect(endpoint, null)
        val error = awaitStatus(ConnectionStatus.ERROR)
        assertEquals((0..5).toList(), retries)
        assertEquals(7, server.requestCount)
        assertTrue(error.connectionMessage.orEmpty().contains("上限"))
        for (attempt in 0..10) {
            val cap = minOf(30_000L, 1_000L shl attempt)
            repeat(20) { assertTrue(retryDelayMs(attempt) in cap / 2..cap) }
        }
    }

    @Test
    fun authenticationFailureDuringRetryStopsWithoutAnonymousFallback() = withSession {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(401))
        connect(endpoint, "private-token")
        val error = awaitStatus(ConnectionStatus.ERROR)
        assertTrue(error.connectionMessage.orEmpty().contains("401"))
        assertFalse(error.toString().contains("private-token"))
        assertEquals(listOf(0), retries)
        repeat(2) {
            assertEquals("Bearer private-token", server.takeRequest(2, TimeUnit.SECONDS)?.getHeader("Authorization"))
        }
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun malformedHandshakeDoesNotRetry() = withSession {
        enqueueSocket().initializeReply = """{"type":"bridge"}"""
        connect(endpoint, null)
        val error = awaitStatus(ConnectionStatus.ERROR)
        assertTrue(error.connectionMessage.orEmpty().contains("旧桥"))
        assertTrue(retries.isEmpty())
    }

    @Test
    fun failedResumeBlocksSendingUntilManualSelectionAndIgnoresOtherEndpoints() = withSession {
        recent["ws://localhost:${server.port}"] = "unrelated"
        val first = enqueueSocket()
        connect("$endpoint/", null)
        awaitStatus(ConnectionStatus.CONNECTED)
        assertEquals(sample("initialized"), first.frame(1))
        select(CodexAction.ThreadSelected("t"))
        disconnect()
        val second = enqueueSocket(initializeId = 2)
        connect(endpoint, null)
        val resume = second.frame(2)
        assertEquals(sample("chat")["resume"], JsonObject(resume - "id"))
        second.peer.send("""{"id":${resume.getValue("id")},"error":{"code":-32000,"message":"missing"}}""")
        val failed = awaitStatus(ConnectionStatus.CONNECTED)
        assertTrue(failed.ready)
        assertTrue(failed.resumeFailed)
        assertFalse(failed.canSend)
        assertNull(failed.threadId)
        assertEquals(3, second.snapshot().size)
        assertEquals("t", recent[endpoint])
        val manual = scope.launch { this@withSession.resume("chosen") }
        val chosen = second.frame(3)
        assertEquals(JsonPrimitive("chosen"), chosen.getValue("params").jsonObject["threadId"])
        second.peer.send("""{"id":${chosen.getValue("id")},"result":{"thread":{"id":"chosen"}}}""")
        val history = second.frame(4)
        second.peer.send("""{"id":${history.getValue("id")},"result":{"data":[]}}""")
        manual.join()
        assertTrue(ui.value.canSend)
        assertEquals("chosen", recent[endpoint])
        assertEquals("unrelated", recent["ws://localhost:${server.port}"])
        assertFalse(second.hasFrame { "thread/start" in it || "turn/start" in it })
    }

    @Test
    fun ambiguousSteerResyncsOnceWithoutStartingANewTurn() = withSession {
        val socket = enqueueSocket()
        connect(endpoint, null)
        awaitStatus(ConnectionStatus.CONNECTED)
        select(CodexAction.ThreadSelected("t", turns = listOf(Json.parseToJsonElement(
            """{"id":"r","status":"inProgress","items":[]}""",
        ).jsonObject)))
        var draft = "more"
        val sendingJob = scope.launch { send(draft) { draft = "" } }
        val steer = socket.frame(2)
        assertEquals(sample("chat")["steer"], JsonObject(steer - "id"))
        socket.peer.send("""{"id":${steer.getValue("id")},"result":{"turnId":"unexpected"}}""")
        val restore = socket.frame(3)
        assertEquals(sample("chat")["resume"], JsonObject(restore - "id"))
        socket.peer.send("""{"id":${restore.getValue("id")},"result":{"thread":{"id":"t"}}}""")
        val history = socket.frame(4)
        socket.peer.send("""{"id":${history.getValue("id")},"result":{"data":[]}}""")
        sendingJob.join()
        assertTrue(ui.value.deliveryUncertain)
        assertFalse(ui.value.canSend)
        assertEquals("more", draft)
        assertEquals(5, socket.snapshot().size)
        assertFalse(socket.hasFrame { "turn/start" in it })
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
private fun JsonObject.withParams(overrides: String): JsonObject {
    val params = getValue("params").jsonObject + Json.parseToJsonElement(overrides).jsonObject
    return JsonObject(this + ("params" to JsonObject(params)))
}
private fun sampleRequest(name: String): ServerRequest =
    (Json.decodeFrame(sample(name).toString()) as CodexMessage.Request).value

private suspend inline fun <reified T : CodexMessage> kotlinx.coroutines.flow.Flow<CodexMessage>.firstOfType(): T =
    first { it is T } as T
