package dev.codexui.tasks

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 只访问数字回环 MockWebServer；不启动桥、模型或真实 app-server。 */
class TaskBoardClientTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    private lateinit var client: TaskBoardClient
    private val endpoint get() = "http://127.0.0.1:${server.port}"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)
        http = OkHttpClient()
        client = TaskBoardClient(http)
    }

    @After
    fun tearDown() {
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdownNow()
        server.shutdown()
    }

    @Test
    fun constructionDoesNotRequestAndOnlyExplicitNumericLoopbackOriginsAreAccepted() = runBlocking {
        TaskBoardClient()
        assertEquals(0, server.requestCount)
        for (address in listOf("", "127.0.0.1:${server.port}", "$endpoint/", "$endpoint/tasks", "$endpoint?x=1",
            "$endpoint#fragment", "http://localhost:${server.port}", "http://127.1:${server.port}",
            "http://2130706433:${server.port}", "http://127.0.0.1:0", "http://127.0.0.1:65536",
            "http://127.0.0.1:080", "https://127.0.0.1:${server.port}", "http://[::1]:${server.port}",
            "http://user:private@127.0.0.1:${server.port}", "http://127.0.0.1.example:${server.port}", " $endpoint")) {
            val error = failure { client.read(address) }
            assertEquals("INVALID_ENDPOINT", error.code)
            assertFalse(error.resultMayHaveCommitted)
            assertFalse(error.toString().contains("private"))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun readUsesOneGetWithExactOriginAndStrictPageFields() = runBlocking {
        server.enqueue(reply(snapshot(revision = 5, rows = listOf(task(status = "claimed")))))
        val result = client.read(endpoint)
        assertEquals(5L, result.revision)
        val task = result.tasks.single()
        assertEquals("root", task.id)
        assertEquals("根任务", task.title)
        assertEquals("claimed", task.status)
        assertEquals(25.5, task.progress, 0.0)
        assertEquals(0, task.depth)
        assertNull(task.parentId)
        assertEquals("原始要求", task.requirements)
        assertEquals(listOf("保留用户数据"), task.acceptance)
        assertEquals("session", task.sessionId)
        assertEquals("agent", task.agentId)
        assertNotNull(result.raw["board"])
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals("/api/tasks", request.path)
        assertEquals(endpoint, request.getHeader("Origin"))
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
        assertEquals(0L, request.bodySize)
    }

    @Test
    fun defaultHttpPortUsesCanonicalOriginWithoutConnectingToPort80() = runBlocking {
        val observed = AtomicReference<Call>()
        val inspectOnly = TaskBoardClient(http.newBuilder().eventListener(object : EventListener() {
            override fun callStart(call: Call) {
                observed.set(call)
                // callStart 在入队执行连接之前触发；不访问设备上可能存在的真实服务。
                call.cancel()
            }
        }).build())
        val error = failure { inspectOnly.read("http://127.0.0.1:80") }
        assertEquals("NETWORK_FAILED", error.code)
        assertFalse(error.resultMayHaveCommitted)
        val request = observed.get().request()
        assertEquals("http://127.0.0.1/api/tasks", request.url.toString())
        assertEquals("http://127.0.0.1", request.header("Origin"))
        assertTrue(observed.get().isCanceled())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun emptyBoardsMaximumReadableRevisionAndPriorityOrderedChildrenRemainReadable() = runBlocking {
        server.enqueue(reply(snapshot(9_007_199_254_740_991L, emptyList())))
        val empty = client.read(endpoint)
        assertEquals(9_007_199_254_740_991L, empty.revision)
        assertTrue(empty.tasks.isEmpty())
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))

        // 服务端按优先级而非树遍历排序；子任务可以先于父任务出现。
        val child = task().patched("id", JsonPrimitive("child"))
            .patched("parentId", JsonPrimitive("root")).patched("depth", JsonPrimitive(1))
        server.enqueue(reply(snapshot(rows = listOf(child, task()))))
        val tree = client.read(endpoint)
        assertEquals(listOf("child", "root"), tree.tasks.map { it.id })
        assertEquals("root", tree.tasks.first().parentId)
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
    }

    @Test
    fun pauseAndResumeSendOnlyFixedCommandsAndRequireTheNextRevisionAndExpectedState() = runBlocking {
        server.enqueue(reply(snapshot(11, listOf(task(status = "paused")))))
        assertEquals(11L, client.pause(endpoint, "root", 10).revision)
        val pause = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", pause.method)
        assertEquals("/api/tasks/command", pause.path)
        assertEquals(endpoint, pause.getHeader("Origin"))
        assertEquals(Json.parseToJsonElement("""{"command":"pause","args":["root"],"expectedRevision":10}"""),
            Json.parseToJsonElement(pause.body.readUtf8()))
        server.enqueue(reply(snapshot(12, listOf(task(status = "needs_reconcile")))))
        assertEquals(12L, client.resume(endpoint, "root", 11).revision)
        val resume = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("resume", Json.parseToJsonElement(resume.body.readUtf8()).jsonObject["command"]?.let { (it as JsonPrimitive).content })
        for (response in listOf(snapshot(10, listOf(task(status = "paused"))), snapshot(9, listOf(task(status = "paused"))),
            snapshot(12, listOf(task(status = "paused"))), snapshot(11, listOf(task())), snapshot(11, emptyList()))) {
            server.enqueue(reply(response))
            val error = failure { client.pause(endpoint, "root", 10) }
            assertEquals("RESULT_UNKNOWN", error.code)
            assertTrue(error.resultMayHaveCommitted)
            assertTrue(error.message.orEmpty().contains("重新读取"))
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun invalidMutationIdentityOrRevisionNeverSendsARequest() = runBlocking {
        for (id in listOf("", " root", "root\n", "constructor", "root/__proto__/x")) {
            assertFalse(failure { client.pause(endpoint, id, 0) }.resultMayHaveCommitted)
        }
        for (revision in listOf(-1L, 9_007_199_254_740_991L, Long.MAX_VALUE)) {
            assertFalse(failure { client.resume(endpoint, "root", revision) }.resultMayHaveCommitted)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun redirectsAndCredentialChallengesAreNotFollowedAndNeverLeakServerBodies() = runBlocking {
        for (status in listOf(302, 307, 308, 401, 403, 409, 503)) {
            server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", "$endpoint/private")
                .setBody("/data/private/key secret server body"))
            val error = failure { client.pause(endpoint, "root", 0) }
            assertTrue(error.resultMayHaveCommitted)
            assertFalse(error.toString().contains("secret"))
            assertFalse(error.toString().contains("/data/private"))
            assertNull(error.cause)
            if (status == 409) assertEquals("REVISION_CONFLICT", error.code)
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun failedWritesAreOneShotEvenForRetryAfterZeroOrConnectionLossAfterRequest() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        val serviceError = failure { client.pause(endpoint, "root", 0) }
        assertEquals("HTTP_503", serviceError.code)
        assertTrue(serviceError.resultMayHaveCommitted)
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val disconnected = failure { client.pause(endpoint, "root", 0) }
        assertTrue(disconnected.resultMayHaveCommitted)
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun injectedProxyCookieAuthenticationDnsAndInterceptorsCannotEscapeTheLocalTransport() = runBlocking {
        val injected = AtomicInteger()
        val unsafe = http.newBuilder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = throw AssertionError("不能调用注入的 DNS")
            })
            .cookieJar(object : CookieJar {
                override fun loadForRequest(url: HttpUrl): List<Cookie> {
                    injected.incrementAndGet()
                    return listOf(Cookie.Builder().name("secret").value("cookie").domain("127.0.0.1").build())
                }
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) { injected.incrementAndGet() }
            })
            .authenticator { _, response -> injected.incrementAndGet(); response.request.newBuilder().header("Authorization", "secret").build() }
            .proxyAuthenticator { _, response -> injected.incrementAndGet(); response.request }
            .addInterceptor { chain -> injected.incrementAndGet(); chain.proceed(chain.request().newBuilder().header("Authorization", "secret").build()) }
            .addNetworkInterceptor { chain -> injected.incrementAndGet(); chain.proceed(chain.request()) }
            .build()
        val isolated = TaskBoardClient(unsafe)
        server.enqueue(reply(snapshot()).setHeader("Set-Cookie", "secret=value"))
        isolated.read(endpoint)
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Proxy-Authorization"))
        assertNull(request.getHeader("Cookie"))
        server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=private"))
        failure { isolated.read(endpoint) }
        assertEquals(0, injected.get())
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun invalidUtf8OversizeChunkedOrDeclaredBodiesDeepJsonAndNonJsonNeverBecomeSnapshots() = runBlocking {
        val oversized = " ".repeat(1024 * 1024 + 1)
        val cases = listOf(
            reply("{"), reply("null"), reply("[]"), reply("[".repeat(80) + "0" + "]".repeat(80)),
            reply(snapshot()).setHeader("Content-Type", "text/plain"),
            reply(snapshot()).setHeader("Content-Type", "application/json; charset=latin1"),
            reply(snapshot()).addHeader("Content-Type", "application/json"),
            MockResponse().setHeader("Content-Type", "application/json").setBody(Buffer().write(byteArrayOf(0xc3.toByte(), 0x28))),
            reply(oversized), MockResponse().setHeader("Content-Type", "application/json").setChunkedBody(oversized, 8192),
        )
        for (response in cases) {
            server.enqueue(response)
            assertFalse(failure { client.read(endpoint) }.resultMayHaveCommitted)
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        }
        val bracesInText = task().patched("title", JsonPrimitive("{[\\\"".repeat(20)))
        server.enqueue(reply(snapshot(rows = listOf(bracesInText))))
        assertEquals(1, client.read(endpoint).tasks.size)
    }

    @Test
    fun nullWrongNumericTypesUnknownStatesDuplicateIdsAndBrokenParentReferencesFailClosed() = runBlocking {
        val badRows = listOf(
            task().patched("title", JsonNull), task().patched("requirements", JsonPrimitive(3)),
            task().patched("progress", JsonPrimitive("25")), task().patched("progress", JsonPrimitive(-0.1)),
            task().patched("progress", JsonPrimitive(100.1)), task().patched("depth", JsonPrimitive(4)),
            task().patched("depth", JsonPrimitive(0.5)), task().patched("status", JsonPrimitive("completed")),
            task().patched("acceptance", JsonArray(emptyList())), task().patched("acceptance", JsonArray(listOf(JsonNull))),
            task().patched("parentId", JsonPrimitive("missing")), JsonObject(task() - "parentId"),
            task().patched("claim", JsonPrimitive("agent")), task().patched("status", JsonPrimitive("claimed")),
            task(status = "claimed").patched("claim", buildJsonObject { put("agentId", "agent"); put("sessionId", 1); put("token", 1) }),
        )
        for (row in badRows) {
            server.enqueue(reply(snapshot(rows = listOf(row))))
            assertEquals("INVALID_RESPONSE", failure { client.read(endpoint) }.code)
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        }
        server.enqueue(reply(snapshot(rows = listOf(task(), task()))))
        assertEquals("INVALID_RESPONSE", failure { client.read(endpoint) }.code)
        for (revision in listOf("\"1\"", "-1", "0.5", "1e0", "9007199254740992", "null")) {
            val response = snapshot().replace("\"revision\":0", "\"revision\":$revision")
            server.enqueue(reply(response))
            assertEquals("INVALID_RESPONSE", failure { client.read(endpoint) }.code)
        }
    }

    @Test
    fun cancellingSuspendedReadCancelsTheUnderlyingOkHttpCallWithoutRetry() = runBlocking {
        val observed = AtomicReference<Call>()
        val cancellable = TaskBoardClient(http.newBuilder().eventListener(object : EventListener() {
            override fun callStart(call: Call) { observed.set(call) }
        }).build())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async(start = CoroutineStart.UNDISPATCHED) { cancellable.read(endpoint) }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        pending.cancelAndJoin()
        assertTrue(pending.isCancelled)
        assertTrue(observed.get().isCanceled())
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    private suspend fun failure(block: suspend () -> Unit): TaskBoardClientException {
        try { block() } catch (error: TaskBoardClientException) { return error }
        throw AssertionError("预期任务客户端拒绝请求或响应")
    }

    private fun reply(raw: String) = MockResponse().setHeader("Content-Type", "application/json; charset=utf-8").setBody(raw)

    private fun task(status: String = "ready"): JsonObject = buildJsonObject {
        put("id", "root"); put("title", "根任务"); put("requirements", "原始要求")
        put("status", status); put("progress", 25.5); put("depth", 0); put("parentId", JsonNull)
        put("acceptance", JsonArray(listOf(JsonPrimitive("保留用户数据"))))
        put("claim", if (status in setOf("claimed", "pending_review")) buildJsonObject {
            put("agentId", "agent"); put("sessionId", "session"); put("token", 1)
        } else JsonNull)
    }

    private fun snapshot(revision: Long = 0, rows: List<JsonObject> = listOf(task())): String = buildJsonObject {
        put("revision", revision)
        put("board", buildJsonObject {
            put("version", 1); put("rootId", if (rows.isEmpty()) JsonNull else JsonPrimitive("root"))
            put("tokenSequence", 1); put("eventSequence", 1); put("audit", JsonArray(emptyList()))
            put("tasks", JsonArray(rows))
        })
    }.toString()

    private fun JsonObject.patched(key: String, value: JsonElement) = JsonObject(this + (key to value))
}
