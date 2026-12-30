package dev.codexui.domain

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf

/**
 * Immutable text shared by successive reducer snapshots. The current block
 * absorbs small deltas, but a new snapshot never retains its parent or the
 * parent's flattened string. Only readers pay for joining the blocks.
 */
class StreamText private constructor(
    private val blocks: PersistentList<String>,
    private val start: Int,
    val length: Int,
    flat: String?,
    blank: Boolean? = null,
) {
    @Volatile private var cached = flat
    @Volatile private var blankCache = blank

    // Inspect snapshot costs without requesting the string being measured.
    internal val isMaterialized: Boolean get() = cached != null

    // Offsets are relative to the retained text, not the start of the first
    // storage block. A rolling log can start partway through that block.
    internal fun forEachChunk(from: Int, until: Int, visit: (String, Int, Int) -> Unit) {
        require(from in 0..until && until <= length)
        if (from == until) return
        cached?.let { visit(it, from, until); return }
        var offset = -start
        for (i in blocks.indices) {
            val block = blocks[i]
            val end = offset + block.length
            if (from < end) visit(block, maxOf(0, from - offset), minOf(block.length, until - offset))
            if (until <= end) return
            offset = end
        }
    }

    internal fun substring(range: IntRange): String {
        if (range.isEmpty()) return ""
        cached?.let { return it.substring(range) }
        val size = range.last - range.first + 1
        val text = StringBuilder(size)
        forEachChunk(range.first, range.last + 1) { block, from, until -> text.append(block, from, until) }
        return text.toString()
    }

    override fun toString(): String {
        cached?.let { return it }
        // Copy directly into a single exact-size buffer, including when the
        // first block is a suffix. No temporary substrings or builder growth.
        val chars = CharArray(length)
        var position = 0
        for (i in blocks.indices) {
            val block = blocks[i]
            val from = if (i == 0) start else 0
            block.toCharArray(chars, position, from, block.length)
            position += block.length - from
        }
        return chars.concatToString().also { cached = it }
    }

    // Group membership is checked on every reply delta. Don't flatten even
    // when a long whitespace-only prefix is followed by its first visible text.
    fun isBlank(): Boolean = blankCache ?: (if (start == 0) blocks.all { it.isBlank() }
        else toString().isBlank()).also { blankCache = it }

    internal fun append(delta: String, limit: Int = Int.MAX_VALUE): StreamText {
        if (delta.isEmpty()) return this
        if (delta.length >= limit) {
            var cut = delta.length - limit
            // A pair can also straddle the old output and this delta.
            if (delta[cut].isLowSurrogate() &&
                (if (cut == 0) blocks.lastOrNull()?.lastOrNull() else delta[cut - 1])?.isHighSurrogate() == true
            ) cut++
            return of(delta.substring(cut))
        }
        if (length == 0) return of(delta)
        val last = blocks.last()
        val next = if (delta.length <= BLOCK - last.length) {
            blocks.set(blocks.lastIndex, last + delta)
        } else blocks.add(delta)
        val cut = (length - (limit - delta.length)).coerceAtLeast(0)
        if (cut == 0) {
            val blank = blankCache?.let { it && delta.isBlank() }
            return StreamText(next, start, length + delta.length,
                if (next.size == 1 && start == 0) next[0] else null, blank)
        }

        // Discard whole blocks and move a cursor inside the first survivor.
        // Only tool logs roll, so the number of blocks here is bounded.
        var skip = start + cut
        var head = 0
        while (skip >= next[head].length) skip -= next[head++].length
        val previous = if (skip > 0) next[head][skip - 1] else next[head - 1].last()
        val split = next[head][skip].isLowSurrogate() && previous.isHighSurrogate()
        if (split && ++skip == next[head].length) {
            head++
            skip = 0
        }
        var retained = next
        repeat(head) { retained = retained.removeAt(0) }
        return StreamText(retained, skip, if (split) limit - 1 else limit, null)
    }

    // Shared full blocks need no character comparison. Verify offsets as
    // well as identities: a rolling tail can share a block but start later.
    internal fun startsWith(other: StreamText): Boolean {
        if (this === other) return true
        if (length < other.length) return false
        if (other.length == 0) return true
        val a = cached
        val b = other.cached
        if (a != null && b != null) return if (length == other.length) a == b else a.startsWith(b)
        if (length == other.length && blocks.last().last() != other.blocks.last().last()) return false
        var i = 0
        var j = 0
        var left = start
        var right = other.start
        while (j < other.blocks.size) {
            val x = blocks[i]
            val y = other.blocks[j]
            val n = minOf(x.length - left, y.length - right)
            if ((x !== y || left != right) && !x.regionMatches(left, y, right, n)) return false
            left += n
            right += n
            if (left == x.length) { i++; left = 0 }
            if (right == y.length) { j++; right = 0 }
        }
        return true
    }

    override fun equals(other: Any?): Boolean =
        other is StreamText && length == other.length && startsWith(other)

    override fun hashCode(): Int = toString().hashCode()

    companion object {
        private const val BLOCK = 256
        private val empty = StreamText(persistentListOf(), 0, 0, "")
        fun of(value: String) = if (value.isEmpty()) empty
            else StreamText(persistentListOf(value), 0, value.length, value)
    }
}
