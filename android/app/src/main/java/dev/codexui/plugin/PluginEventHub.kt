package dev.codexui.plugin

import dev.codexui.domain.CodexEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/**
 * Connection-scoped event journal for plugin waits.
 *
 * A SharedFlow alone is not sufficient here: a fast turn can complete between
 * api.send() returning and api.wait() registering. Keeping a bounded journal
 * lets wait() consume that event exactly once while the connection and thread
 * filters prevent a different session from satisfying the wait.
 */
internal data class PluginEventRecord(
    val sequence: Long,
    val connection: Long,
    val threadId: String?,
    val turnId: String?,
    val event: CodexEvent,
)

internal class PluginEventHub(
    private val historyLimit: Int = 512,
) {
    private class Waiter(
        val connection: Long,
        val threadId: String?,
        val turnId: String?,
        val method: String,
        val afterSequence: Long,
        val result: CompletableDeferred<PluginEventRecord> = CompletableDeferred(),
    )

    private val lock = Any()
    private val history = ArrayDeque<PluginEventRecord>()
    private val waiters = mutableListOf<Waiter>()
    private var activeConnection = 0L
    private var nextSequence = 0L

    fun begin(connection: Long) {
        synchronized(lock) {
            activeConnection = connection
            history.clear()
            waiters.forEach { it.result.cancel() }
            waiters.clear()
        }
    }

    fun cursor(): Long = synchronized(lock) { nextSequence }

    fun emit(
        connection: Long,
        event: CodexEvent,
        threadId: String?,
        turnId: String?,
    ): PluginEventRecord? {
        synchronized(lock) {
            if (connection != activeConnection) return null
            val record = PluginEventRecord(++nextSequence, connection, threadId, turnId, event)
            history.addLast(record)
            while (history.size > historyLimit) history.removeFirst()

            val matched = waiters.filter { matches(it, record) }
            matched.forEach {
                waiters.remove(it)
                it.result.complete(record)
            }
            return record
        }
    }

    suspend fun await(
        connection: Long,
        threadId: String?,
        turnId: String?,
        method: String,
        afterSequence: Long,
        timeoutMs: Long,
    ): PluginEventRecord {
        val waiter: Pair<Waiter?, PluginEventRecord?> = synchronized(lock) {
            val existing = history.firstOrNull {
                it.sequence > afterSequence &&
                    matches(connection, threadId, turnId, method, it)
            }
            if (existing != null) {
                return@synchronized null to existing
            }
            val pending = Waiter(connection, threadId, turnId, method, afterSequence)
            waiters += pending
            pending to null
        }
        val pending = waiter.first
        val existing = waiter.second
        if (existing != null) return existing
        checkNotNull(pending)
        return try {
            withTimeout(timeoutMs.coerceAtLeast(1)) { pending.result.await() }
        } finally {
            synchronized(lock) { waiters.remove(pending) }
        }
    }

    private fun matches(waiter: Waiter, record: PluginEventRecord): Boolean =
        matches(
            waiter.connection,
            waiter.threadId,
            waiter.turnId,
            waiter.method,
            record,
        )

    private fun matches(
        connection: Long,
        threadId: String?,
        turnId: String?,
        method: String,
        record: PluginEventRecord,
    ): Boolean =
        record.connection == connection &&
            record.sequence > 0 &&
            record.event.method == method &&
            (threadId == null || record.threadId == threadId) &&
            (turnId == null || record.turnId == turnId)
}
