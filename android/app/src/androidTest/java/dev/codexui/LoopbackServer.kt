package dev.codexui

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** No network beyond the emulator. Assertions and responses run on the test thread. */
internal class LoopbackServer : AutoCloseable {
    private val server = MockWebServer()
    private val frames = LinkedBlockingQueue<Pair<WebSocket, String>>()
    private lateinit var peer: WebSocket
    private val fixtures = InstrumentationRegistry.getInstrumentation().context.assets
        .open("app-server-0.178.0.json").bufferedReader().use {
            Json.parseToJsonElement(it.readText()).jsonObject
        }

    fun listen(): String {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        acceptConnection()
        return "ws://127.0.0.1:${server.port}"
    }

    private fun acceptConnection() {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                frames.add(webSocket to text)
            }
        }))
    }

    fun restart() {
        acceptConnection()
        assertTrue(peer.close(1012, "test restart"))
    }

    private fun receive(): JsonObject {
        val (socket, text) = frames.poll(15, TimeUnit.SECONDS) ?: error("Timed out awaiting client frame")
        peer = socket
        return Json.parseToJsonElement(text).jsonObject
    }

    fun send(frame: String) {
        assertTrue(peer.send(frame))
    }

    fun sendFixture(name: String) = send(fixtures.getValue(name).toString())

    fun expectFixture(name: String) = assertEquals(fixtures.getValue(name), receive())

    private fun respond(request: JsonObject, result: String) {
        send("""{"id":${request.getValue("id")},"result":$result}""")
    }

    fun reply(method: String, result: String): JsonObject {
        val request = receive()
        assertEquals(method, request.getValue("method").jsonPrimitive.content)
        respond(request, result)
        return request.getValue("params").jsonObject
    }

    fun reject(method: String): JsonObject {
        val request = receive()
        assertEquals(method, request.getValue("method").jsonPrimitive.content)
        send("""{"id":${request.getValue("id")},"error":{"code":-32000,"message":"busy"}}""")
        return request.getValue("params").jsonObject
    }

    fun handshake() {
        reply("initialize", fixtures.getValue("success").jsonObject.getValue("result").toString())
        expectFixture("initialized")
    }

    fun loadLists() {
        // The two independent initial queries may be issued in either order.
        val pending = mutableMapOf(
            "thread/list" to """{"data":[{"id":"t","name":"Device history","cwd":"/example"}]}""",
            "model/list" to """{"data":[{"model":"base","isDefault":true},
                {"model":"m","supportedReasoningEfforts":["low","high"],"defaultReasoningEffort":"low"}]}""",
        )
        while (pending.isNotEmpty()) {
            val request = receive()
            val method = request.getValue("method").jsonPrimitive.content
            respond(request, pending.remove(method) ?: error("Unexpected startup method: $method"))
        }
    }

    fun startTurn(): JsonObject {
        // Opening a new thread also starts an independent list refresh.
        val requests = List(2) { receive() }.associateBy { it.getValue("method").jsonPrimitive.content }
        respond(requests.getValue("thread/list"), """{"data":[]}""")
        val turn = requests.getValue("turn/start")
        respond(turn, """{"turn":{"id":"r","status":"inProgress"}}""")
        return turn.getValue("params").jsonObject
    }

    fun assertIdle() = assertFalse("Unexpected extra client frame", frames.isNotEmpty())

    override fun close() {
        // Only the client has an OkHttp Call to cancel. MockWebServer owns the
        // upgraded server socket and closes it on shutdown.
        server.shutdown()
    }
}
