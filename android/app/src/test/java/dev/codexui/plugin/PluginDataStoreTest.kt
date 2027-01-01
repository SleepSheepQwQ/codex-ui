package dev.codexui.plugin

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginDataStoreTest {
    private val scope = PluginDataScope("plugin", "task")

    private class RecordingPersistence(initial: String? = null) : PluginDataPersistence {
        var document = initial
        var reads = 0
        var writes = 0
        var failRead = false
        var failWrite = false

        override fun read(): String? {
            reads++
            if (failRead) throw IOException("模拟读取失败")
            return document
        }

        override fun writeAtomic(document: String) {
            if (failWrite) throw IOException("模拟写入失败")
            this.document = document
            writes++
        }
    }

    private fun failure(code: String, block: () -> Unit): PluginDataException {
        try {
            block()
        } catch (failure: PluginDataException) {
            assertEquals(code, failure.code)
            return failure
        }
        throw AssertionError("预期失败：$code")
    }

    @Test
    fun pluginTaskAndSharedSpacesHaveIndependentKeysAndRevisions() {
        val store = PluginDataStore()
        val scopes = listOf(
            PluginDataScope("a", "b/c"), PluginDataScope("a/b", "c"),
            PluginDataScope("a"), PluginDataScope("other", "b/c"),
        )
        for ((index, space) in scopes.withIndex()) {
            assertEquals(0L, store.snapshot(space).revision)
            assertNull(store.read(space, "same"))
            store.transact(space, 0, mapOf("same" to JsonPrimitive(index)))
        }
        for ((index, space) in scopes.withIndex()) {
            assertEquals(JsonPrimitive(index), store.read(space, "same"))
            assertEquals(1L, store.snapshot(space).revision)
        }
        store.set(scopes.first(), "same", JsonPrimitive("changed"))
        assertEquals(2L, store.snapshot(scopes.first()).revision)
        assertEquals(1L, store.snapshot(scopes.last()).revision)
        assertNull(store.read(PluginDataScope("a", "not-created"), "same"))
    }

    @Test
    fun oneCommitUpdatesMultipleKeysAndNullIsNotDeletion() {
        val persistence = RecordingPersistence()
        val store = PluginDataStore(persistence)
        val initial = store.transact(scope, 0, mapOf("a" to JsonPrimitive(1), "nil" to JsonNull))
        assertEquals(1L, initial.revision)
        assertEquals(JsonNull, store.read(scope, "nil"))
        assertNull(store.read(scope, "missing"))
        val next = store.transact(scope, 1, mapOf("b" to JsonPrimitive(2)), setOf("a", "nil", "missing"))
        assertEquals(2L, next.revision)
        assertEquals(mapOf("b" to JsonPrimitive(2)), next.values)
        assertEquals(2, persistence.writes)
        assertEquals(3L, store.transact(scope, 2).revision)
        assertEquals(4L, store.transact(scope, 3, removeKeys = setOf("missing")).revision)
        assertEquals(4, persistence.writes)
    }

    @Test
    fun conflictNeverWritesAndExposesActualRevisionWithoutRetry() {
        val persistence = RecordingPersistence()
        val store = PluginDataStore(persistence)
        val saved = store.transact(scope, 0, mapOf("a" to JsonPrimitive(1)))
        val document = persistence.document
        val conflict = failure("REVISION_CONFLICT") {
            store.transact(scope, 0, mapOf("a" to JsonPrimitive(2), "b" to JsonPrimitive(3)))
        } as PluginDataConflictException
        assertEquals(0L, conflict.expectedRevision)
        assertEquals(1L, conflict.actualRevision)
        assertEquals(saved, store.snapshot(scope))
        assertEquals(document, persistence.document)
        assertEquals(1, persistence.writes)
    }

    @Test
    fun failedPersistenceLeavesCommittedStateAndReloadUnchanged() {
        val persistence = RecordingPersistence()
        val store = PluginDataStore(persistence)
        val before = store.transact(scope, 0, mapOf("old" to JsonPrimitive("kept")))
        val document = persistence.document
        persistence.failWrite = true
        val error = failure("PERSISTENCE_FAILED") {
            store.transact(scope, 1, mapOf("new" to JsonPrimitive("lost")), setOf("old"))
        }
        assertTrue(error.cause is IOException)
        assertEquals(before, store.snapshot(scope))
        assertEquals(document, persistence.document)
        assertEquals(before, PluginDataStore(persistence).snapshot(scope))
        persistence.failWrite = false
        assertEquals(2L, store.set(scope, "new", JsonPrimitive("saved")).revision)
        assertEquals(JsonPrimitive("saved"), PluginDataStore(persistence).read(scope, "new"))
    }

    @Test
    fun reloadRestoresAllSpacesRevisionsAndJsonTypes() {
        val persistence = InMemoryPluginDataPersistence()
        val store = PluginDataStore(persistence)
        val values = Json.parseToJsonElement("""{"nested":{"array":[null,true,1,1.5,"true","12"]}}""").jsonObject
        store.transact(scope, 0, values)
        store.transact(scope, 1)
        val shared = PluginDataScope("plugin")
        store.set(shared, "status", JsonPrimitive("shared"))
        val reloaded = PluginDataStore(persistence)
        assertEquals(store.snapshot(scope), reloaded.snapshot(scope))
        assertEquals(store.snapshot(shared), reloaded.snapshot(shared))
        assertEquals(2L, reloaded.snapshot(scope).revision)
        assertEquals(1L, reloaded.snapshot(shared).revision)
        assertEquals(3L, reloaded.transact(scope, 2).revision)
    }

    @Test
    fun loadIsLazyAndReadFailureDoesNotBlockConstructionOrCreateAnEmptyReplacement() {
        val persistence = RecordingPersistence().apply { failRead = true }
        val store = PluginDataStore(persistence)
        assertEquals(0, persistence.reads)
        failure("PERSISTENCE_FAILED") { store.snapshot(scope) }
        failure("PERSISTENCE_FAILED") { store.set(scope, "a", JsonPrimitive(1)) }
        assertEquals(0, persistence.writes)
        assertNull(persistence.document)
        persistence.failRead = false
        assertEquals(0L, store.snapshot(scope).revision)
    }

    @Test
    fun malformedDocumentsFailExplicitlyAndAreNeverOverwritten() {
        val invalid = listOf(
            "", "not json", "[]", "{}", """{"version":"1","scopes":[]}""",
            """{"version":1,"scopes":{}}""",
            """{"version":1,"scopes":[],"unexpected":true}""",
            document("""{"pluginId":"plugin","taskId":null,"revision":-1,"values":{}}"""),
            document("""{"pluginId":"plugin","taskId":null,"revision":1.5,"values":{}}"""),
            document("""{"pluginId":"plugin","taskId":null,"revision":9007199254740992,"values":{}}"""),
            document("""{"pluginId":"plugin","revision":1,"values":{}}"""),
            document("""{"pluginId":"plugin","taskId":"","revision":1,"values":{}}"""),
            document("""{"pluginId":"plugin","taskId":null,"revision":1,"values":{"constructor":1}}"""),
            document("""{"pluginId":"plugin","taskId":null,"revision":1,"values":[]}"""),
        )
        for (raw in invalid) {
            val persistence = RecordingPersistence(raw)
            val store = PluginDataStore(persistence)
            failure("CORRUPT_DATA") { store.snapshot(scope) }
            failure("CORRUPT_DATA") { store.set(scope, "replacement", JsonPrimitive(1)) }
            assertEquals(raw, persistence.document)
            assertEquals(0, persistence.writes)
        }
        val entry = """{"pluginId":"plugin","taskId":null,"revision":1,"values":{}}"""
        val persistence = RecordingPersistence(document("$entry,$entry"))
        failure("CORRUPT_DATA") { PluginDataStore(persistence).snapshot(scope) }
        assertEquals(0, persistence.writes)
    }

    @Test
    fun unsupportedVersionsIncludingFutureVersionCannotBeResetByWriting() {
        for (version in listOf(0, 2, 999)) {
            val raw = """{"version":$version,"scopes":[]}"""
            val persistence = RecordingPersistence(raw)
            val store = PluginDataStore(persistence)
            failure("UNSUPPORTED_VERSION") { store.snapshot(scope) }
            failure("UNSUPPORTED_VERSION") { store.transact(scope, 0, mapOf("a" to JsonPrimitive(1))) }
            assertEquals(raw, persistence.document)
            assertEquals(0, persistence.writes)
        }
    }

    @Test
    fun mutableInputAndReturnedSnapshotsCannotAliasCommittedData() {
        val children = mutableListOf<JsonElement>(JsonPrimitive("before"))
        val nested = mutableMapOf<String, JsonElement>("children" to JsonArray(children))
        val changes = mutableMapOf<String, JsonElement>("object" to JsonObject(nested))
        val store = PluginDataStore()
        val committed = store.transact(scope, 0, changes)
        changes.clear()
        nested["injected"] = JsonPrimitive(true)
        children[0] = JsonPrimitive("after")
        (committed.values as MutableMap<String, JsonElement>).clear()
        val expected = Json.parseToJsonElement("""{"children":["before"]}""")
        assertEquals(expected, store.read(scope, "object"))
        @Suppress("UNCHECKED_CAST")
        val plain = PluginDataJson.toAny(store.read(scope, "object")!!) as MutableMap<String, Any?>
        @Suppress("UNCHECKED_CAST")
        (plain["children"] as MutableList<Any?>)[0] = "tampered"
        assertEquals(expected, store.read(scope, "object"))
        assertEquals(1L, store.snapshot(scope).revision)
    }

    @Test
    fun invalidScopesKeysAndAmbiguousTransactionsNeverCommit() {
        val persistence = RecordingPersistence()
        val store = PluginDataStore(persistence)
        for (id in listOf("", " ", " a", "a ", "a\u0000b", "a\u0085b", "a".repeat(257))) {
            failure("INVALID_SCOPE") { store.snapshot(PluginDataScope(id)) }
            failure("INVALID_SCOPE") { store.snapshot(PluginDataScope("plugin", id)) }
        }
        for (key in listOf("", " key", "key ", "a\u007fb", "x".repeat(257), "__proto__",
            "x.constructor.y", "x/prototype", "x[\"__proto__\"]", "x['constructor']")) {
            failure("INVALID_KEY") { store.set(scope, key, JsonPrimitive(1)) }
            failure("INVALID_KEY") { store.set(scope, "valid", JsonObject(mapOf(key to JsonNull))) }
        }
        failure("INVALID_TRANSACTION") { store.transact(scope, -1) }
        failure("INVALID_TRANSACTION") { store.transact(scope, PluginDataStore.MAX_REVISION + 1) }
        failure("INVALID_TRANSACTION") { store.transact(scope, 0, mapOf("a" to JsonNull), setOf("a")) }
        failure("CAPACITY_EXCEEDED") {
            store.transact(scope, 0, removeKeys = (0..256).map { "key$it" }.toSet())
        }
        assertEquals(0L, store.snapshot(scope).revision)
        assertEquals(0, persistence.writes)
    }

    @Test
    fun byteKeyScopeAndDocumentLimitsRejectWholeTransaction() {
        fun checkLimit(limits: PluginDataLimits, changes: Map<String, JsonElement>) {
            val persistence = RecordingPersistence()
            val store = PluginDataStore(persistence, limits)
            failure("CAPACITY_EXCEEDED") { store.transact(scope, 0, changes) }
            assertTrue(store.snapshot(scope).values.isEmpty())
            assertEquals(0, persistence.writes)
        }
        checkLimit(PluginDataLimits(maxValueBytes = 7), mapOf("a" to JsonPrimitive("中文"))) // UTF-8 为 8 字节。
        checkLimit(PluginDataLimits(maxScopeBytes = 10), mapOf("a" to JsonPrimitive("123")))
        checkLimit(PluginDataLimits(maxKeysPerScope = 1), mapOf("a" to JsonNull, "b" to JsonNull))
        checkLimit(PluginDataLimits(maxDocumentBytes = 20), mapOf("a" to JsonNull))
        val persistence = RecordingPersistence()
        val store = PluginDataStore(persistence, PluginDataLimits(maxScopes = 1))
        val before = store.set(scope, "a", JsonPrimitive(1))
        val document = persistence.document
        failure("CAPACITY_EXCEEDED") { store.set(PluginDataScope("other"), "a", JsonPrimitive(2)) }
        assertEquals(before, store.snapshot(scope))
        assertEquals(document, persistence.document)
        assertEquals(1, persistence.writes)
    }

    @Test
    fun structuralLimitsAndNonFiniteJsonAreRejectedBeforeSerialization() {
        val store = PluginDataStore(limits = PluginDataLimits(maxDepth = 2, maxNodes = 5))
        val deep = JsonObject(mapOf("nested" to JsonObject(mapOf("tooDeep" to JsonPrimitive(1)))))
        failure("CAPACITY_EXCEEDED") { store.set(scope, "a", deep) }
        val wide = JsonArray(List(5) { JsonNull })
        failure("CAPACITY_EXCEEDED") { store.set(scope, "a", wide) }
        for (number in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            failure("INVALID_VALUE") { store.set(scope, "a", JsonPrimitive(number)) }
        }
        assertEquals(0L, store.snapshot(scope).revision)
    }

    @Test
    fun corruptExcessiveNestingIsRejectedBeforeParsingAndQuotedBracketsAreNotNesting() {
        val raw = document("""{"pluginId":"plugin","taskId":"task","revision":1,"values":{"a":${"[".repeat(1000)}0${"]".repeat(1000)}}}""")
        val persistence = RecordingPersistence(raw)
        failure("CORRUPT_DATA") { PluginDataStore(persistence).snapshot(scope) }
        assertEquals(0, persistence.writes)
        assertEquals(raw, persistence.document)
        val goodPersistence = InMemoryPluginDataPersistence()
        val good = PluginDataStore(goodPersistence)
        val brackets = JsonPrimitive("[".repeat(100) + "\\\"{" + "]".repeat(100))
        good.set(scope, "brackets", brackets)
        assertEquals(brackets, PluginDataStore(goodPersistence).read(scope, "brackets"))
    }

    @Test
    fun revisionExhaustionFailsWithoutWriting() {
        val raw = document("""{"pluginId":"plugin","taskId":"task","revision":9007199254740991,"values":{}}""")
        val persistence = RecordingPersistence(raw)
        val store = PluginDataStore(persistence)
        assertEquals(PluginDataStore.MAX_REVISION, store.snapshot(scope).revision)
        failure("REVISION_EXHAUSTED") { store.transact(scope, PluginDataStore.MAX_REVISION) }
        assertEquals(raw, persistence.document)
        assertEquals(0, persistence.writes)
    }

    @Test
    fun anyConversionPreservesTypesCopiesContainersAndRejectsUnsafeValues() {
        val input = mutableMapOf<String, Any?>("a" to mutableListOf(null, true, 1L, 1.5, "true", "12"))
        val converted = PluginDataJson.fromAny(input)
        input.clear()
        val plain = PluginDataJson.toAny(converted) as Map<*, *>
        val values = plain["a"] as List<*>
        assertNull(values[0])
        assertEquals(true, values[1])
        assertEquals(1L, values[2])
        assertEquals(1.5, values[3])
        assertEquals("true", values[4])
        assertEquals("12", values[5])
        failure("INVALID_VALUE") { PluginDataJson.fromAny(Double.NaN) }
        failure("INVALID_VALUE") { PluginDataJson.fromAny(Any()) }
        failure("INVALID_KEY") { PluginDataJson.fromAny(mapOf(1 to "value")) }
        failure("INVALID_KEY") { PluginDataJson.fromAny(mapOf("a" to mapOf("constructor" to 1))) }
        val cyclic = mutableListOf<Any?>()
        cyclic.add(cyclic)
        failure("INVALID_VALUE") { PluginDataJson.fromAny(cyclic) }
        val cyclicMap = mutableMapOf<String, Any?>()
        cyclicMap["self"] = cyclicMap
        failure("INVALID_VALUE") { PluginDataJson.fromAny(cyclicMap) }
    }

    @Test
    fun concurrentCompareAndSetHasExactlyOneWinnerAndNoMixedKeys() {
        val store = PluginDataStore()
        val count = 16
        val ready = CountDownLatch(count)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(count)
        try {
            val futures = (0 until count).map { owner ->
                pool.submit(Callable {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    try {
                        store.transact(scope, 0, mapOf("owner" to JsonPrimitive(owner), "sameOwner" to JsonPrimitive(owner)))
                        true
                    } catch (_: PluginDataConflictException) {
                        false
                    }
                })
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertEquals(1, futures.count { it.get(5, TimeUnit.SECONDS) })
            val saved = store.snapshot(scope)
            assertEquals(1L, saved.revision)
            assertEquals(saved.values["owner"], saved.values["sameOwner"])
        } finally {
            start.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun parallelCasRetriesDoNotLoseUpdatesAndSnapshotsStayAtomic() {
        val store = PluginDataStore()
        val workers = 4
        val rounds = 30
        val pool = Executors.newFixedThreadPool(workers)
        val conflicts = AtomicInteger()
        try {
            val futures = (0 until workers).map {
                pool.submit(Callable {
                    repeat(rounds) {
                        while (true) {
                            val before = store.snapshot(scope)
                            assertEquals(before.values["left"], before.values["right"])
                            val value = JsonPrimitive(before.revision + 1)
                            try {
                                store.transact(scope, before.revision, mapOf("left" to value, "right" to value))
                                break
                            } catch (_: PluginDataConflictException) {
                                conflicts.incrementAndGet()
                            }
                        }
                    }
                })
            }
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            val saved = store.snapshot(scope)
            assertEquals((workers * rounds).toLong(), saved.revision)
            assertEquals(JsonPrimitive(workers * rounds), saved.values["left"])
            assertEquals(saved.values["left"], saved.values["right"])
            assertFalse(saved.values.isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun nioFileAdapterCommitsReloadsAndDoesNotLeaveTemporaryFiles() {
        val directory = Files.createTempDirectory("plugin-data-test").toFile()
        val target = directory.resolve("data.json")
        try {
            val store = PluginDataStore(AtomicFilePluginDataPersistence(target))
            assertEquals(0L, store.snapshot(scope).revision)
            val expected = store.set(scope, "a", JsonPrimitive("中文"))
            assertEquals(expected, PluginDataStore(AtomicFilePluginDataPersistence(target)).snapshot(scope))
            assertEquals(listOf("data.json"), directory.listFiles()!!.map { it.name })
            store.set(scope, "b", JsonNull)
            assertEquals(2L, PluginDataStore(AtomicFilePluginDataPersistence(target)).snapshot(scope).revision)
            assertEquals(listOf("data.json"), directory.listFiles()!!.map { it.name })
        } finally {
            Files.deleteIfExists(target.toPath())
            Files.deleteIfExists(directory.toPath())
        }
    }

    @Test
    fun registryReusesNormalizedPathWithoutReadingTheDocumentAtConstruction() {
        val directory = Files.createTempDirectory("plugin-data-registry").toFile()
        val target = directory.resolve("data.json")
        try {
            Files.write(target.toPath(), "corrupt".toByteArray())
            val first = PluginDataStores.forFile(target)
            val second = PluginDataStores.forFile(directory.resolve("not-created/../data.json"))
            assertSame(first, second)
            failure("CORRUPT_DATA") { first.snapshot(scope) }
            assertEquals("corrupt", target.readText())
            // 同一个注册对象加载失败后仍允许用户在外部明确修复文件，而不是缓存空数据。
            Files.delete(target.toPath())
            first.set(scope, "a", JsonPrimitive(1))
            assertEquals(1L, second.snapshot(scope).revision)
        } finally {
            Files.deleteIfExists(target.toPath())
            Files.deleteIfExists(directory.toPath())
        }
    }

    @Test
    fun invalidUtf8AndFailedAtomicReplacementAreExplicitFailures() {
        val directory = Files.createTempDirectory("plugin-data-failure").toFile()
        val target = directory.resolve("data.json")
        val blocker = target.resolve("keep")
        try {
            Files.write(target.toPath(), byteArrayOf(0xc3.toByte(), 0x28))
            val store = PluginDataStore(AtomicFilePluginDataPersistence(target))
            failure("PERSISTENCE_FAILED") { store.snapshot(scope) }
            assertEquals(2L, target.length())
            Files.delete(target.toPath())
            val committed = store.snapshot(scope)
            // 以非空目录阻止 rename；事务不能发布候选状态或删除阻挡目标。
            Files.createDirectory(target.toPath())
            Files.write(blocker.toPath(), byteArrayOf(1))
            failure("PERSISTENCE_FAILED") { store.set(scope, "a", JsonPrimitive(1)) }
            assertEquals(committed, store.snapshot(scope))
            assertTrue(blocker.exists())
            assertEquals(listOf("data.json"), directory.listFiles()!!.map { it.name })
        } finally {
            Files.deleteIfExists(blocker.toPath())
            Files.deleteIfExists(target.toPath())
            Files.deleteIfExists(directory.toPath())
        }
    }

    private fun document(entries: String): String = """{"version":1,"scopes":[$entries]}"""
}
