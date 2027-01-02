package dev.codexui.host

import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class EmbeddedMcpServerTest {
    @Test fun realLoopbackEnforcesOriginTokenAndFramingAndClosesWithoutAnExtraProcess() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val host = HostRuntime()
        host.install(HostModule("base", listOf(HostService("example", 1, listOf(HostAction("read", "read", buildJsonObject {}))) { _, _, _ -> JsonPrimitive("ok") })))
        val adapter = McpHostAdapter(host)
        val token = adapter.expose(host.grant(HostIdentity("test", HostCaller.MODEL), setOf("example" to "read")))
        val server = EmbeddedMcpServer(adapter, scope)
        try {
            val endpoint = server.start()
            val port = java.net.URI(endpoint).port
            assertEquals(endpoint, server.start())
            fun exchange(headers: String, payload: String, framing: String = "Content-Length: ${payload.toByteArray().size}\r\n", method: String = "POST"): String = Socket("127.0.0.1", port).use {
                it.soTimeout = 3000
                it.getOutputStream().write(("$method /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAccept: application/json, text/event-stream\r\nContent-Type: application/json\r\n$headers$framing\r\n$payload").toByteArray())
                it.getInputStream().bufferedReader().readText()
            }
            val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
            val auth = "Authorization: Bearer $token\r\n"
            assertTrue(exchange(auth, ping).startsWith("HTTP/1.1 200"))
            assertTrue(exchange("", ping).startsWith("HTTP/1.1 401"))
            assertTrue(exchange(auth + "Origin: https://evil.example\r\n", ping).startsWith("HTTP/1.1 403"))
            assertTrue(exchange(auth, "", method = "GET").startsWith("HTTP/1.1 405"))
            assertTrue(exchange(auth, ping, "Content-Length: ${ping.length}\r\nContent-Length: ${ping.length}\r\n").startsWith("HTTP/1.1 400"))
            val chunked = "${ping.length.toString(16)}\r\n$ping\r\n0\r\n\r\n"
            assertTrue(exchange(auth, chunked, "Transfer-Encoding: chunked\r\n").startsWith("HTTP/1.1 200"))
            assertTrue(exchange(auth, chunked, "Transfer-Encoding: chunked\r\nContent-Length: 1\r\n").startsWith("HTTP/1.1 400"))
            assertTrue(exchange(auth, "", "Content-Length: 65537\r\n").startsWith("HTTP/1.1 413"))
            // 不发送宣称的 body；服务器必须仅凭 header 立即拒绝未授权连接，而不是占用 body 读取槽。
            Socket("127.0.0.1", port).use {
                it.soTimeout = 1500
                it.getOutputStream().write(("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Length: 65536\r\n\r\n").toByteArray())
                assertTrue(it.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 401"))
            }
            server.close()
            assertNull(server.endpoint)
            assertTrue(runCatching { Socket("127.0.0.1", port).close() }.isFailure)
        } finally { server.close(); scope.cancel() }
    }
    @Test fun cancelledHostCannotStartANewListener() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = EmbeddedMcpServer(McpHostAdapter(HostRuntime()), scope)
        scope.cancel()
        assertTrue(runCatching { server.start() }.isFailure)
        assertNull(server.endpoint)
        server.close()
    }
}
