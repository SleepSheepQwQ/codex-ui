package dev.codexui.transport

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.yield

/**
 * Single reader. Only the wake-up is conflated, never a frame. Replacing a
 * connection discards its backlog in O(1), including when the reader is idle.
 */
internal class SocketMailbox(
    private val maxEntries: Int = 2048,
    private val maxChars: Int = 4 * 1024 * 1024,
) {
    data class Entry(val source: Long, val message: CodexMessage, val chars: Int = 0)

    private val ready = Channel<Unit>(Channel.CONFLATED)
    private var queue = ArrayDeque<Entry>()
    private var chars = 0

    @Synchronized
    fun offer(entry: Entry): Boolean {
        if (queue.size >= maxEntries || entry.chars > maxChars - chars) return false
        queue.addLast(entry)
        chars += entry.chars
        if (queue.size == 1) ready.trySend(Unit)
        return true
    }

    @Synchronized
    fun reset() {
        queue = ArrayDeque()
        chars = 0
    }

    fun close() = ready.close()

    @Synchronized
    private fun poll(): Entry? = queue.removeFirstOrNull()?.also { chars -= it.chars }

    val entries = flow<Entry> {
        while (true) {
            // Poll first: first()/take() may have stopped a prior collection
            // with messages still in the queue and no new wake-up pending.
            var entry = poll()
            if (entry == null) {
                if (ready.receiveCatching().isClosed) break
                continue
            }
            val started = System.nanoTime()
            var count = 0
            while (entry != null) {
                emit(entry)
                // Do not hold a dequeued message across a dispatch boundary.
                if (++count >= 32 || System.nanoTime() - started >= 2_000_000L) {
                    yield()
                    break
                }
                entry = poll()
            }
        }
    }
}
