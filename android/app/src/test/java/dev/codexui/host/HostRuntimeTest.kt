package dev.codexui.host

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class HostRuntimeTest {
    private val empty = buildJsonObject {}
    private fun module(id: String = "base", value: String = "old", userOnly: Boolean = false, dispose: () -> Unit = {}) = HostModule(id,
        listOf(HostService("example", 1, listOf(HostAction("read", "read", empty, userOnly))) { _, _, _ -> JsonPrimitive(value) }), dispose = dispose)
    private fun grant(host: HostRuntime, kind: HostCaller = HostCaller.MODEL) = host.grant(HostIdentity("owner", kind), setOf("example" to "read"))
    private fun code(expected: String, block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
        assertTrue("Expected $expected, got $failure", failure is HostRuntimeException)
        assertEquals(expected, (failure as HostRuntimeException).code)
    }
    @Test fun registrationCallsTheSameVersionedProviderAndRecordsBoundedAudit() = runBlocking {
        val host = HostRuntime(auditLimit = 2); host.install(module())
        val permit = grant(host)
        repeat(3) { assertEquals(JsonPrimitive("old"), host.call(permit, "example", "read", empty)) }
        assertEquals(2, host.auditSnapshot().size)
        assertEquals(3L, host.auditSnapshot().last().sequence)
        assertEquals(setOf("base"), host.inventory.value.modules)
        assertEquals("read", host.describe(permit).single().second.name)
    }
    @Test fun replacementRequiresExplicitTargetAndRevokesOldCapability() = runBlocking {
        val host = HostRuntime(); host.install(module()); val old = grant(host)
        code("EXPLICIT_REPLACEMENT_REQUIRED") { host.install(module("new", "new")) }
        host.install(module("new", "new"), setOf("example"))
        assertEquals("REVOKED", (runCatching { host.call(old, "example", "read", empty) }.exceptionOrNull() as HostRuntimeException).code)
        assertEquals(JsonPrimitive("new"), host.call(grant(host), "example", "read", empty))
        host.uninstall("base") // 被替换实现卸载不移除新服务。
        assertEquals(JsonPrimitive("new"), host.call(grant(host), "example", "read", empty))
    }
    @Test fun rejectsIncompatibleReplacementAndMissingDependenciesWithoutPartialInstall() {
        val host = HostRuntime(); host.install(module())
        val changed = module("next").let { it.copy(services = it.services.map { service -> service.copy(version = 2) }) }
        code("INCOMPATIBLE_API") { host.install(changed, setOf("example")) }
        code("MISSING_DEPENDENCY") { host.install(HostModule("consumer", emptyList(), listOf(HostDependency("missing", 1)))) }
        assertEquals(setOf("base"), host.inventory.value.modules)
        host.install(HostModule("consumer", emptyList(), listOf(HostDependency("example", 1))))
        code("DEPENDENTS_ACTIVE") { host.uninstall("base") }
        host.uninstall("consumer"); host.uninstall("base")
        assertTrue(host.inventory.value.modules.isEmpty())
    }
    @Test fun onlyUserCanReceiveUserOnlyActionsAndRevocationDoesNotReplay() = runBlocking {
        val host = HostRuntime(); host.install(module(userOnly = true))
        code("USER_ONLY") { grant(host) }
        val permit = grant(host, HostCaller.USER)
        assertEquals(JsonPrimitive("old"), host.call(permit, "example", "read", empty))
        host.revoke(permit)
        assertEquals("REVOKED", (runCatching { host.call(permit, "example", "read", empty) }.exceptionOrNull() as HostRuntimeException).code)
    }
    @Test fun inFlightCallBlocksUninstallAndReplacementAndRevokeFencesItsReturn() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        val host = HostRuntime()
        host.install(HostModule("base", listOf(HostService("example", 1, listOf(HostAction("read", "read", empty))) { _, _, _ ->
            entered.complete(Unit); finish.await(); JsonPrimitive("committed")
        })))
        val permit = grant(host)
        val pending = async { runCatching { host.call(permit, "example", "read", empty) } }
        entered.await()
        code("BUSY") { host.uninstall("base") }
        code("BUSY") { host.install(module("new"), setOf("example")) }
        host.revoke(permit); finish.complete(Unit)
        assertEquals("REVOKED", (pending.await().exceptionOrNull() as HostRuntimeException).code)
        host.uninstall("base")
    }
    @Test fun scopeAndContributionsAreDetachedAndCleanupFailureDoesNotResurrectModule() = runBlocking {
        val scope = mutableMapOf("taskId" to "a")
        var seen: String? = null
        val host = HostRuntime()
        host.install(HostModule("base", listOf(HostService("example", 1, listOf(HostAction("read", "read", empty))) { invocation, _, _ ->
            seen = invocation.identity.scope["taskId"]; JsonPrimitive("ok")
        }), contributions = listOf(HostContribution("page", "app.page", payload = "component factory")), dispose = { error("failed cleanup") }))
        val permit = host.grant(HostIdentity("owner", HostCaller.MODEL, scope), setOf("example" to "read"))
        scope["taskId"] = "forged"
        host.call(permit, "example", "read", empty)
        assertEquals("a", seen)
        assertEquals("component factory", host.contributions("app.page").single().payload)
        host.uninstall("base")
        assertTrue(host.contributions("app.page").isEmpty())
        code("REVOKED") { host.describe(permit) }
    }
    @Test fun replacementAndUninstallReleaseRevokedGrantCapacity() {
        val host = HostRuntime(); host.install(module())
        repeat(256) { grant(host) }
        host.install(module("replacement"), setOf("example"))
        repeat(256) { grant(host) }
        host.uninstall("replacement")
        host.install(module("third"))
        repeat(256) { grant(host) }
        assertTrue(runCatching { grant(host) }.isFailure)
    }
    @Test fun replacementCannotIntroduceIndirectDependencyCycle() {
        val host = HostRuntime()
        host.install(module())
        val middle = HostModule("middle", listOf(HostService("middleService", 1,
            listOf(HostAction("read", "read", empty))) { _, _, _ -> empty }), listOf(HostDependency("example", 1)))
        host.install(middle)
        val next = module("replacement").copy(dependencies = listOf(HostDependency("middleService", 1)))
        code("DEPENDENCY_CYCLE") { host.install(next, setOf("example")) }
        assertEquals(setOf("base", "middle"), host.inventory.value.modules)
        assertTrue(host.isActive(grant(host)))
    }
    @Test fun schemaAndIdentityCannotBeChangedThroughMutableContainers(): Unit = runBlocking {
        val schemaFields = mutableMapOf<String, kotlinx.serialization.json.JsonElement>("type" to JsonPrimitive("object"))
        val host = HostRuntime()
        host.install(HostModule("base", listOf(HostService("example", 1,
            listOf(HostAction("read", "read", JsonObject(schemaFields)))) { invocation, _, _ ->
                assertTrue(runCatching { (invocation.identity.scope as MutableMap<String, String>)["taskId"] = "forged" }.isFailure)
                empty
            })))
        schemaFields["type"] = JsonPrimitive("string")
        val permit = host.grant(HostIdentity("model", HostCaller.MODEL, mapOf("taskId" to "real")), setOf("example" to "read"))
        assertEquals(JsonPrimitive("object"), host.describe(permit).single().second.inputSchema["type"])
        host.call(permit, "example", "read", empty)
    }
    @Test fun cancelledCallReleasesInFlightSlotAndRecordsCancellation() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val host = HostRuntime()
        host.install(HostModule("base", listOf(HostService("example", 1, listOf(HostAction("read", "read", empty))) { _, _, _ ->
            entered.complete(Unit); CompletableDeferred<Unit>().await(); empty
        })))
        val pending = launch { host.call(grant(host), "example", "read", empty) }
        entered.await(); pending.cancelAndJoin()
        assertEquals("cancelled", host.auditSnapshot().single().outcome)
        host.uninstall("base")
    }
    @Test fun concurrentCallsAreBoundedAndReleaseCapacity() = runBlocking {
        val entered = java.util.concurrent.atomic.AtomicInteger()
        val finish = CompletableDeferred<Unit>()
        val host = HostRuntime()
        host.install(HostModule("base", listOf(HostService("example", 1, listOf(HostAction("read", "read", empty))) { _, _, _ ->
            entered.incrementAndGet(); finish.await(); empty
        })))
        val permit = grant(host)
        val pending = List(256) { async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { host.call(permit, "example", "read", empty) } }
        assertEquals(256, entered.get())
        assertEquals("BUSY", (runCatching { host.call(permit, "example", "read", empty) }.exceptionOrNull() as HostRuntimeException).code)
        finish.complete(Unit); pending.forEach { it.await() }
        assertEquals(empty, host.call(permit, "example", "read", empty))
        host.uninstall("base")
    }
}
