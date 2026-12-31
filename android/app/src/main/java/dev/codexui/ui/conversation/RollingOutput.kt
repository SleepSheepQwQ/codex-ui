package dev.codexui.ui.conversation

import dev.codexui.domain.StreamText

// A scrolling window shifts every offset, but most storage strings survive.
// Keep newline offsets relative to those strings, not to the window.
internal class RollingOutput {
    private class Lines(val block: String, val from: Int) {
        val offsets: IntArray
        val size: Int

        init {
            var found = IntArray(0)
            var count = 0
            var at = block.indexOf('\n', from)
            while (at >= 0) {
                if (count == found.size) {
                    found = found.copyOf(minOf(block.length - from, maxOf(4, count * 2)))
                }
                found[count++] = at
                at = block.indexOf('\n', at + 1)
            }
            offsets = found
            size = count
        }

        fun firstAtOrAfter(start: Int): Int {
            if (start == from) return 0
            val found = offsets.binarySearch(start, 0, size)
            return if (found < 0) -found - 1 else found
        }
    }

    // Snapshots own only immutable exclusive ends. Create a range when the
    // lazy list asks for it, not for every offscreen row on every update.
    private class Ranges(val ends: IntArray) : AbstractList<IntRange>(), RandomAccess {
        override val size get() = ends.size
        override fun get(index: Int): IntRange =
            (if (index == 0) 0 else ends[index - 1]) until ends[index]
    }

    private var chunks = ArrayList<Lines>()
    private var spare = ArrayList<Lines>()
    private var ends = IntArray(64)

    val blockCount get() = chunks.size
    val lineBytes get() = chunks.sumOf { it.offsets.size } * Int.SIZE_BYTES
    val scratchBytes get() = ends.size * Int.SIZE_BYTES
    fun rangeBytes(ranges: List<IntRange>) = ((ranges as? Ranges)?.ends?.size ?: 0) * Int.SIZE_BYTES

    fun split(text: StreamText, previous: List<IntRange>, onScan: ((Int) -> Unit)?): List<IntRange> {
        var count = 0
        var start = 0
        var lines = 0
        fun emit(end: Int) {
            if (count == ends.size) ends = ends.copyOf(count * 2)
            ends[count++] = end
            start = end
            lines = 0
        }

        var position = 0
        var last = '\u0000'
        var old = 0
        text.forEachChunk(0, text.length) { block, from, limit ->
            // Skip discarded blocks. A correction, a copied flat string or a
            // rewritten tail cannot reuse offsets just because lengths match.
            while (old < chunks.size && chunks[old].block !== block) old++
            val cached = if (old < chunks.size) chunks[old++] else null
            val breaks = if (cached != null && cached.from <= from) cached else {
                onScan?.invoke(limit - from)
                Lines(block, from)
            }
            spare.add(breaks)
            val base = position - from
            val end = base + limit
            var next = breaks.firstAtOrAfter(from)
            while (true) {
                val width = start + OUTPUT_WIDTH
                val eighth = next + OUTPUT_LINES - lines - 1
                if (eighth < breaks.size && base + breaks.offsets[eighth] < width) {
                    emit(base + breaks.offsets[eighth] + 1)
                    next = eighth + 1
                } else if (width < end) {
                    // At a storage seam wait for the next character, just
                    // like the flat splitter, before cutting CRLF or a pair.
                    val i = width - base
                    val before = if (i == 0) last else block[i - 1]
                    emit(if (cutsPair(before, block[i])) width - 1 else width)
                    while (next < breaks.size && base + breaks.offsets[next] < start) next++
                } else {
                    lines += breaks.size - next
                    break
                }
            }
            position = end
            last = block[limit - 1]
        }
        if (start < position) emit(position)
        chunks.clear()
        val empty = chunks
        chunks = spare
        spare = empty
        if (previous.size != count) return Ranges(ends.copyOf(count))
        for (i in 0 until count) {
            val oldEnd = if (previous is Ranges) previous.ends[i] else previous[i].last + 1
            if (ends[i] != oldEnd) return Ranges(ends.copyOf(count))
        }
        return previous
    }
}
