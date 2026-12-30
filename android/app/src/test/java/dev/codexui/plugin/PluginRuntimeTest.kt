package dev.codexui.plugin

import dev.codexui.domain.CodexEvent
import dev.codexui.domain.PluginContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRuntimeTest {
    private open class FakeHost : PluginHost {
        override var context = PluginContext(
            threadId = "thread-1",
            turnId = "turn-1",
            model = "model",
            effort = "high",
            cwd = "/work",
            busy = true,
            window = 100L,
            used = 25L,
            free = 75L,
            usedPercent = 25.0,
            usedTotal = 40L,
            output = 10L,
            cached = 5L,
            turns = 2,
            lastError = buildJsonObject { put("message", "none") },
            lastAgentText = "hello",
            models = listOf("model"),
            event = null,
        )
        override var event = CodexEvent("turn/completed", buildJsonObject {})
        val logs = mutableListOf<String>()
        val values = mutableMapOf<String, Any?>()
        var stopped = false

        override fun log(message: String) { logs += message }
        override fun toast(message: String) { logs += "toast:$message" }
        override suspend fun sleep(milliseconds: Long) = Unit
        override suspend fun send(text: String, options: Map<String, Any?>) = "turn-2"
        override suspend fun wait(method: String, timeoutMs: Long) = mapOf("method" to method)
        override suspend fun newThread(options: Map<String, Any?>) = "thread-2"
        override suspend fun archive(threadId: String?) = true
        override suspend fun remove(threadId: String?) = true
        override suspend fun interrupt() = true
        override suspend fun list(options: Map<String, Any?>) = listOf(mapOf("id" to "thread-1"))
        override suspend fun read(threadId: String?) = mapOf("id" to threadId)
        override suspend fun call(method: String, params: Map<String, Any?>) = mapOf("method" to method)
        override fun get(key: String) = values[key]
        override fun set(key: String, value: Any?) { values[key] = value }
        override fun stop() { stopped = true }
        override fun isStopped() = stopped
    }

    @Test fun cacheIsBoundedAndNeverReusesHostOrVariables() = runBlocking {
        val runtime = PluginRuntime()
        val program = "var n = 0; n += ctx.used; api.set('n', n); return n;"
        val a = FakeHost()
        val b = FakeHost().apply { context = context.copy(used = 80L) }
        assertTrue(runtime.check(program).ok)
        assertEquals(25L, runtime.run(program, a))
        assertEquals(80L, runtime.run(program, b))
        assertEquals(25L, a.values["n"])
        assertEquals(80L, b.values["n"])
        assertEquals(1, runtime.parseCount)
        assertEquals(5L, runtime.run(program.replace("ctx.used", "5"), a))
        repeat(16) { assertTrue(runtime.check("return $it;").ok) }
        assertEquals(25L, runtime.run(program, a))
        assertEquals(19, runtime.parseCount)
    }

    @Test fun awaitRefreshesAliasesButNotTriggerAndCallsStayOnOwner() = runBlocking {
        val owner = Thread.currentThread()
        val host = object : FakeHost() {
            override suspend fun sleep(milliseconds: Long) {
                assertTrue(owner === Thread.currentThread())
                context = context.copy(used = 88L)
                event = CodexEvent("later", buildJsonObject {})
            }
        }
        val result = PluginRuntime().run("""
            var alias = ctx; api.log(ctx.used); await api.sleep(1);
            api.log(alias.used); return ctx.event.method;
        """.trimIndent(), host)
        assertEquals("turn/completed", result)
        assertEquals(listOf("25", "88"), host.logs)
    }

    @Test fun cancelledHostActionCannotResumeOrReplay() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val host = object : FakeHost() {
            override suspend fun sleep(milliseconds: Long) {
                ready.complete(Unit)
                awaitCancellation()
            }
        }
        val runtime = PluginRuntime()
        val job = launch { runtime.run("api.log('start'); await api.sleep(1); api.log('late');", host) }
        withTimeout(3000) { ready.await(); job.cancelAndJoin() }
        assertEquals(listOf("start"), host.logs)
        assertTrue(runCatching { runtime.run("while(true) {}", host) }.exceptionOrNull()?.message?.contains("2 万") == true)
    }

    @Test
    fun supportsBranchesLoopsFunctionsAndAwaitedActions() = runBlocking {
        val host = FakeHost()
        val result = PluginRuntime().run(
            """
            function twice(x) { return x * 2; }
            var sum = 0;
            for (var i = 0; i < 4; i += 1) { sum += twice(i); }
            if (ctx.free > 50) {
                api.log("free=" + ctx.free);
                await api.send("hello", { threadId: ctx.threadId });
            }
            return sum;
            """.trimIndent(),
            host,
        )
        assertEquals(12L, result)
        assertEquals(listOf("free=75"), host.logs)
    }

    @Test
    fun quotedOperatorsAndDelimitersRemainStrings() = runBlocking {
        val runtime = PluginRuntime()
        val host = FakeHost()
        val script = """return "check-" + ctx.model + "-" + ctx.effort;"""
        assertEquals("check-model-high", runtime.run(script, host))
        assertEquals("!+;})", runtime.run("""return "!" + "+" + ";" + "}" + ")";""", host))
        assertEquals(";", runtime.run("""return ";";""", host))
        assertEquals(-3L, runtime.run("return 1 - 4;", host))
        runtime.run("""api.log(")");""", host)
        assertEquals(listOf(")"), host.logs)
    }

    @Test
    fun checkRejectsUnsupportedSyntaxAndStopGuardsLoops() = runBlocking {
        val runtime = PluginRuntime()
        assertTrue(runtime.check("var x = ;").ok.not())
        val host = FakeHost()
        val failed = try {
            runtime.run("while (true) { api.stop(); }", host)
            false
        } catch (_: Exception) {
            true
        }
        assertTrue(failed)
    }

    @Test
    fun doesNotExposeArbitraryGlobalsOrAllowContextWrites() = runBlocking {
        val runtime = PluginRuntime()
        val unknown = runCatching { runtime.run("return eval(\"1\");", FakeHost()) }
        assertTrue(unknown.isFailure)
        val write = runCatching { runtime.run("ctx.used = 1;", FakeHost()) }
        assertTrue(write.isFailure)
        val nestedWrite = runCatching { runtime.run("ctx.models.push(\"other\");", FakeHost()) }
        assertTrue(nestedWrite.isFailure)
    }

    @Test
    fun exposesJsonAndSharedPluginStorage() = runBlocking {
        val host = FakeHost()
        val value = PluginRuntime().run(
            """
            api.set("count", 3);
            return api.json({ count: api.get("count"), ok: true });
            """.trimIndent(),
            host,
        )
        assertEquals("""{"count":3,"ok":true}""", value)
    }
}
