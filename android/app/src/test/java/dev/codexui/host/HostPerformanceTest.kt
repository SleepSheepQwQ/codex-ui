package dev.codexui.host

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** CI 可重复的轻量诊断，不把共享 runner 数字当作 Android 真机性能验收。 */
class HostPerformanceTest {
    private val empty = buildJsonObject {}
    private val value = JsonPrimitive("ok")
    private val warmup = 5_000
    private val samples = 20_000

    private suspend fun measure(label: String, call: suspend () -> Unit) {
        repeat(warmup) { call() }
        val times = LongArray(samples)
        val began = System.nanoTime()
        repeat(samples) { index ->
            val start = System.nanoTime()
            call()
            times[index] = System.nanoTime() - start
        }
        val elapsed = (System.nanoTime() - began).coerceAtLeast(1)
        times.sort()
        fun percentile(percent: Int) = times[((samples - 1) * percent) / 100]
        println("HOST_BENCH label=$label samples=$samples warmup=$warmup calls_per_second=${samples * 1_000_000_000L / elapsed} " +
            "p50_ns=${percentile(50)} p95_ns=${percentile(95)} p99_ns=${percentile(99)}")
        assertTrue(times.first() >= 0)
    }

    @Test fun directAndKernelCallsWithFullAuditRings() = runBlocking {
        val service = HostService("example", 1, listOf(HostAction("read", "read", empty))) { _, _, _ -> value }
        val identity = HostIdentity("benchmark", HostCaller.MODEL)
        val invocation = HostInvocation(identity, "example", "read")
        measure("provider-direct") { service.invoke(invocation, "read", empty); Unit }
        for (limit in listOf(512, 4096)) {
            val host = HostRuntime(auditLimit = limit)
            host.install(HostModule("base", listOf(service)))
            val permit = host.grant(identity, setOf("example" to "read"))
            measure("kernel-audit-$limit") { host.call(permit, "example", "read", empty); Unit }
            assertEquals(limit, host.auditSnapshot().size)
            assertEquals((warmup + samples).toLong(), host.auditSnapshot().last().sequence)
        }
    }
}
