package dev.codexui.ui.conversation

import dev.codexui.domain.StreamText

// A scrolling window shifts every offset, but most storage strings survive.
// Keep newline offsets relative to those strings, not to the window.
internal class RollingOutput {
    // One pair per OutputIndex. Only exact-sized copies escape a split, so
    // another log can reuse both buffers without changing earlier snapshots.
    class Scratch {
        val lines = Buffer()
        val ends = Buffer()
        val bytes get() = lines.bytes + ends.bytes
    }

    class Buffer {
        private var data = ShortArray(0)
        val bytes get() = data.size * Short.SIZE_BYTES
        fun put(index: Int, offset: Int) {
            if (index == data.size) data = data.copyOf(maxOf(4, index * 2))
            data[index] = offset.toShort()
        }

        operator fun get(index: Int) = data[index].toInt()
        fun snapshot(count: Int) = data.copyOf(count)
    }

    private class Lines(val block: String, val from: Int, buffer: Buffer) {
        private val offsets: ShortArray
        val size get() = offsets.size
        operator fun get(index: Int) = from + offsets[index]

        init {
            var count = 0
            var at = block.indexOf('\n', from)
            while (at >= 0) {
                // Only the retained span is bounded; its starting offset in
                // the underlying string can be larger than Short.MAX_VALUE.
                buffer.put(count++, at - from)
                at = block.indexOf('\n', at + 1)
            }
            offsets = buffer.snapshot(count)
        }

        fun firstAtOrAfter(start: Int): Int {
            if (start == from) return 0
            val found = offsets.binarySearch((start - from).toShort())
            return if (found < 0) -found - 1 else found
        }
    }

    // Snapshots own only immutable exclusive ends. Create a range when the
    // lazy list asks for it, not for every offscreen row on every update.
    private class Ranges(val ends: ShortArray) : AbstractList<IntRange>(), RandomAccess {
        override val size get() = ends.size
        override fun get(index: Int): IntRange =
            (if (index == 0) 0 else ends[index - 1].toInt()) until ends[index].toInt()
    }

    private var chunks = ArrayList<Lines>()
    private var spare = ArrayList<Lines>()

    val blockCount get() = chunks.size
    val lineBytes get() = chunks.sumOf { it.size } * Short.SIZE_BYTES
    fun rangeBytes(ranges: List<IntRange>) = ((ranges as? Ranges)?.ends?.size ?: 0) * Short.SIZE_BYTES

    fun split(
        text: StreamText,
        previous: List<IntRange>,
        scratch: Scratch,
        onScan: ((Int) -> Unit)?,
    ): List<IntRange> {
        require(text.length <= Short.MAX_VALUE)
        val ends = scratch.ends
        var count = 0
        var start = 0
        var lines = 0
        fun emit(end: Int) {
            ends.put(count++, end)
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
                Lines(block, from, scratch.lines)
            }
            spare.add(breaks)
            val base = position - from
            val end = base + limit
            var next = breaks.firstAtOrAfter(from)
            while (true) {
                val width = start + OUTPUT_WIDTH
                val eighth = next + OUTPUT_LINES - lines - 1
                if (eighth < breaks.size && base + breaks[eighth] < width) {
                    emit(base + breaks[eighth] + 1)
                    next = eighth + 1
                } else if (width < end) {
                    // At a storage seam wait for the next character, just
                    // like the flat splitter, before cutting CRLF or a pair.
                    val i = width - base
                    val before = if (i == 0) last else block[i - 1]
                    emit(if (cutsPair(before, block[i])) width - 1 else width)
                    while (next < breaks.size && base + breaks[next] < start) next++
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
        if (previous.size != count) return Ranges(ends.snapshot(count))
        for (i in 0 until count) {
            val oldEnd = if (previous is Ranges) previous.ends[i].toInt() else previous[i].last + 1
            if (ends[i] != oldEnd) return Ranges(ends.snapshot(count))
        }
        return previous
    }
}
