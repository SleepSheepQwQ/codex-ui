package dev.codexui.host

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class McpHostAdapterTest {
    private fun fixture(): Pair<McpHostAdapter, String> {
        val host = HostRuntime()
        host.install(HostModule("module", listOf(HostService("example", 1,
            listOf(HostAction("read", "读取授权内容", buildJsonObject { put("type", "object") }))) { invocation, _, args ->
                require(args.isEmpty()); buildJsonObject { put("taskId", invocation.identity.scope.getValue("taskId")) }
            })))
        val permit = host.grant(HostIdentity("model", HostCaller.MODEL, mapOf("taskId" to "private-a")), setOf("example" to "read"))
        val adapter = McpHostAdapter(host)
        return adapter to "Bearer ${adapter.expose(permit)}"
    }
    private fun request(method: String, params: String = "{}", id: String = "1") = """{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}"""
    private fun result(reply: McpHttpReply) = (Json.parseToJsonElement(reply.body) as JsonObject)["result"] as JsonObject
    @Test fun initializesListsAndCallsTheSameHostServiceWithoutExternalBackend() = runBlocking {
        val (adapter, token) = fixture()
        val hello = adapter.handle(request("initialize", """{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test","version":"1"}}"""), token)
        assertEquals(200, hello.status)
        assertEquals(JsonPrimitive("2025-11-25"), result(hello)["protocolVersion"])
        assertTrue(adapter.handle(request("tools/list"), token).body.contains("example.read"))
        val called = adapter.handle(request("tools/call", """{"name":"example.read","arguments":{}}""", id = "\"typed-id\""), token)
        assertTrue(called.body.contains("private-a"))
        assertEquals(JsonPrimitive("typed-id"), (Json.parseToJsonElement(called.body) as JsonObject)["id"])
        assertEquals(202, adapter.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", token).status)
    }
    @Test fun missingWrongAndRevokedTokensCannotDiscoverCapabilities() = runBlocking {
        val (adapter, token) = fixture()
        assertEquals(401, adapter.handle(request("tools/list"), null).status)
        assertEquals(401, adapter.handle(request("tools/list"), "Bearer forged").status)
        adapter.revoke(token.removePrefix("Bearer "))
        assertEquals(401, adapter.handle(request("tools/list"), token).status)
    }
    @Test fun rejectsUnknownToolsBadArgumentsBatchesAndUnsupportedProtocol() = runBlocking {
        val (adapter, token) = fixture()
        assertTrue(adapter.handle(request("tools/call", """{"name":"example.delete","arguments":{}}"""), token).body.contains("-32602"))
        val failure = adapter.handle(request("tools/call", """{"name":"example.read","arguments":{"taskId":"forged"}}"""), token)
        assertEquals(JsonPrimitive(true), result(failure)["isError"])
        assertFalse(failure.body.contains("private-a"))
        assertTrue(adapter.handle("[]", token).body.contains("-32600"))
        assertTrue(adapter.handle("{", token).body.contains("-32700"))
        assertEquals(400, adapter.handle(request("ping"), token, "2099-99-99").status)
        assertEquals(413, adapter.handle("x".repeat(65_537), token).status)
        assertEquals(400, adapter.handle("[".repeat(25), token).status)
    }
    @Test fun closeRevokesEveryCredentialAndDoesNotPretendToExecuteUnsupportedMethods() = runBlocking {
        val (adapter, token) = fixture()
        assertTrue(adapter.handle(request("tasks/execute"), token).body.contains("-32601"))
        adapter.close()
        assertEquals(401, adapter.handle(request("ping"), token).status)
    }
    @Test fun unknownNotificationsAreAcceptedWithoutExecutingRequestMethods() = runBlocking {
        val (adapter, token) = fixture()
        assertEquals(202, adapter.handle("""{"jsonrpc":"2.0","method":"notifications/future"}""", token).status)
        assertEquals(202, adapter.handle("""{"jsonrpc":"2.0","method":"tools/call","params":{"name":"example.read"}}""", token).status)
    }
    @Test fun externallyRevokedPermitsAreRejectedAndStaleCredentialSlotsAreReclaimed() = runBlocking {
        val host = HostRuntime()
        host.install(HostModule("base", listOf(HostService("example", 1, listOf(HostAction("read", "read", buildJsonObject {}))) { _, _, _ -> JsonPrimitive("ok") })))
        val adapter = McpHostAdapter(host)
        repeat(60) {
            val permit = host.grant(HostIdentity("model", HostCaller.MODEL), setOf("example" to "read"))
            val token = "Bearer ${adapter.expose(permit)}"
            assertTrue(adapter.accepts(token))
            host.revoke(permit)
            assertFalse(adapter.accepts(token))
            assertEquals(401, adapter.handle(request("ping"), token).status)
        }
    }
    @Test fun oversizedProviderResultsFailWithoutReturningSecretsOrReplaying() = runBlocking {
        var calls = 0
        val host = HostRuntime()
        host.install(HostModule("base", listOf(HostService("example", 1, listOf(HostAction("read", "read", buildJsonObject {}))) { _, _, _ ->
            calls++; JsonPrimitive("private".repeat(100_000))
        })))
        val adapter = McpHostAdapter(host)
        val token = "Bearer ${adapter.expose(host.grant(HostIdentity("model", HostCaller.MODEL), setOf("example" to "read")))}"
        val reply = adapter.handle(request("tools/call", """{"name":"example.read"}"""), token)
        assertEquals(JsonPrimitive(true), result(reply)["isError"])
        assertTrue(reply.body.contains("RESULT_TOO_LARGE"))
        assertTrue(reply.body.toByteArray().size <= McpHostAdapter.MAX_BYTES)
        assertFalse(reply.body.contains("private"))
        assertEquals(1, calls)
    }
}
