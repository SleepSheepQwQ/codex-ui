package dev.codexui.plugin

import dev.codexui.domain.CodexEvent
import dev.codexui.domain.PluginContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRuntimeTest {
    private class FakeHost : PluginHost {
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
        override val event = CodexEvent("turn/completed", buildJsonObject {
            put("turn", buildJsonObject { put("status", "completed") })
        })
        val logs = mutableListOf<String>()
        val values = mutableMapOf<String, Any?>()
        val actions = mutableListOf<String>()
        val interruptions = mutableListOf<String?>()
        var failSend = false
        var replyTexts: List<String?> = listOf("handoff summary", "takeover confirmed")
        var replyStatuses = listOf("completed", "completed")
        private var waits = 0
        var stopped = false

        override fun log(message: String) { logs += message }
        override fun toast(message: String) { logs += "toast:$message" }
        override suspend fun sleep(milliseconds: Long) = Unit
        override suspend fun send(text: String, options: Map<String, Any?>): String {
            actions += "send:$text"
            check(!failSend) { "模拟发送失败" }
            return "turn-2"
        }
        override suspend fun wait(method: String, timeoutMs: Long): Map<String, Any?> {
            actions += "wait:$method"
            context = context.copy(lastAgentText = replyTexts.getOrNull(waits))
            val status = replyStatuses.getOrNull(waits++) ?: "failed"
            return mapOf("method" to method, "params" to mapOf("turn" to mapOf("status" to status)))
        }
        override suspend fun newThread(options: Map<String, Any?>): String {
            actions += "newThread"
            context = context.copy(threadId = "thread-2", lastAgentText = null)
            return "thread-2"
        }
        override suspend fun archive(threadId: String?): Boolean {
            actions += "archive:$threadId"
            return true
        }
        override suspend fun remove(threadId: String?) = true
        override suspend fun interrupt(threadId: String?): Boolean {
            interruptions += threadId
            return true
        }
        override suspend fun list(options: Map<String, Any?>) = listOf(mapOf("id" to "thread-1"))
        override suspend fun read(threadId: String?) = mapOf("id" to threadId)
        override suspend fun call(method: String, params: Map<String, Any?>) = mapOf("method" to method)
        override suspend fun get(key: String) = values[key]
        override suspend fun set(key: String, value: Any?) { values[key] = value }
        override fun stop() { stopped = true }
        override fun isStopped() = stopped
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

    @Test
    fun interruptForwardsOptionalThreadId() = runBlocking {
        val host = FakeHost()
        PluginRuntime().run("await api.interrupt(); await api.interrupt(\"worker\");", host)
        assertEquals(listOf(null, "worker"), host.interruptions)
    }

    @Test
    fun contextAndItsAliasesReadTheLatestReplyAfterAwait() = runBlocking {
        val host = FakeHost()
        val result = PluginRuntime().run(
            """
            var saved = ctx;
            var before = ctx.lastAgentText;
            await api.wait("turn/completed", 100);
            var summary = saved.lastAgentText;
            await api.newThread({});
            return api.json([before, summary, ctx.lastAgentText, saved.threadId, ctx.event.method]);
            """.trimIndent(),
            host,
        )
        assertEquals("""["hello","handoff summary",null,"thread-2","turn/completed"]""", result)
    }

    @Test
    fun handoffArchivesOnlyAfterConfirmedTakeoverAndKeepsTheSummaryAcrossCreation() = runBlocking {
        val host = FakeHost()
        val script = PluginDefaults.all.first { it.id == "auto-handoff" }
        assertTrue(!script.enabled)
        assertEquals("thread-2", PluginRuntime().run(script.code, host))
        assertEquals(listOf("send", "wait", "newThread", "send", "wait", "archive"),
            host.actions.map { it.substringBefore(':') })
        assertTrue(host.actions[3].endsWith("handoff summary"))
        assertEquals("archive:thread-1", host.actions.last())
    }

    @Test
    fun handoffFailuresNeverArchiveTheOldThread() = runBlocking {
        val script = PluginDefaults.all.first { it.id == "auto-handoff" }.code
        for (failure in listOf("send", "summary", "interrupted", "takeover")) {
            val host = FakeHost().apply {
                when (failure) {
                    "send" -> failSend = true
                    "summary" -> replyTexts = listOf(null)
                    "interrupted" -> replyStatuses = listOf("interrupted")
                    "takeover" -> replyStatuses = listOf("completed", "failed")
                }
            }
            val result = runCatching { PluginRuntime().run(script, host) }
            if (failure == "send") assertTrue(result.isFailure)
            else assertTrue(result.isSuccess)
            assertTrue("failure=$failure", host.actions.none { it.startsWith("archive:") })
            if (failure != "takeover") assertTrue("failure=$failure", "newThread" !in host.actions)
        }
    }

    private fun dataHost(store: PluginDataStore, scope: PluginDataScope): PluginHost =
        object : PluginHost by FakeHost() {
            private fun result(snapshot: PluginDataSnapshot): Map<String, Any?> = mapOf(
                "revision" to snapshot.revision,
                "values" to PluginDataJson.toAny(JsonObject(snapshot.values)),
            )
            override suspend fun get(key: String): Any? = store.read(scope, key)?.let(PluginDataJson::toAny)
            override suspend fun set(key: String, value: Any?) {
                store.set(scope, key, PluginDataJson.fromAny(value))
            }
            override suspend fun snapshot() = result(store.snapshot(scope))
            override suspend fun transact(
                expectedRevision: Long,
                changes: Map<String, Any?>,
                removeKeys: List<String>,
            ): Map<String, Any?> {
                require(removeKeys.distinct().size == removeKeys.size)
                return result(store.transact(scope, expectedRevision,
                    changes.mapValues { PluginDataJson.fromAny(it.value) }, removeKeys.toSet()))
            }
        }

    @Test
    fun storageBoundaryCopiesNestedInterpreterObjectsWithoutChangingStringTypes() = runBlocking {
        val host = dataHost(PluginDataStore(), PluginDataScope("one", "task"))
        val result = PluginRuntime().run("""
            var value = {nested: {text: "true"}, rows: [1, 2]};
            api.set("value", value);
            value.nested.text = "changed";
            value.rows.push(3);
            var copy = api.get("value");
            copy.nested.text = "other";
            copy.rows.push(4);
            return api.json([api.get("value").nested.text, api.get("value").rows.length]);
        """.trimIndent(), host)
        assertEquals("""["true",2]""", result)
    }

    @Test
    fun taskAndPluginNamespacesStayIsolatedAcrossRuntimeInstances() = runBlocking {
        val store = PluginDataStore()
        val scope = PluginDataScope("one", "task-1")
        PluginRuntime().run("api.set(\"progress\", 7);", dataHost(store, scope))
        assertEquals(7L, PluginRuntime().run("return api.get(\"progress\");", dataHost(store, scope)))
        for (other in listOf(PluginDataScope("one"), PluginDataScope("one", "task-2"),
            PluginDataScope("two", "task-1"))) {
            assertEquals(null, PluginRuntime().run("return api.get(\"progress\");", dataHost(store, other)))
        }
    }

    @Test
    fun runtimeTransactionsCommitSeveralKeysAndRejectStaleRevision() = runBlocking {
        val host = dataHost(PluginDataStore(), PluginDataScope("one"))
        val result = PluginRuntime().run("""
            api.set("obsolete", "old");
            var before = api.snapshot();
            var after = api.transact(before.revision, {status: "claimed", owner: "worker"}, ["obsolete"]);
            return api.json([after.revision, after.values.status, after.values.owner, api.get("obsolete")]);
        """.trimIndent(), host)
        assertEquals("""[2,"claimed","worker",null]""", result)
        val conflict = runCatching { PluginRuntime().run("api.transact(1, {owner: \"late\"});", host) }
        assertTrue(conflict.exceptionOrNull() is PluginDataConflictException)
        assertEquals("worker", PluginRuntime().run("return api.get(\"owner\");", host))
    }

    @Test
    fun invalidStorageValuesAndTransactionShapesNeverCommit() = runBlocking {
        val host = dataHost(PluginDataStore(), PluginDataScope("one"))
        for (script in listOf(
            "var loop = {}; loop.self = loop; api.set(\"bad\", loop);",
            "api.set(\"bad\", ctx);",
            "api.set(\"bad\", 1 / 0);",
            "api.set(\"bad\");",
            "api.transact(-1, {});",
            "api.transact(0.5, {});",
            "api.transact(9007199254740992, {});",
            "api.transact(0, []);",
            "api.transact(0, {}, [1]);",
            "api.transact(0, {}, [\"same\", \"same\"]);",
        )) {
            assertTrue(script, runCatching { PluginRuntime().run(script, host) }.isFailure)
            assertEquals(0L, PluginRuntime().run("return api.snapshot().revision;", host))
        }
    }
}
