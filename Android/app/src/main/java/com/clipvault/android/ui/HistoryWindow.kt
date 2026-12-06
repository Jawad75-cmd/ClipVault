package com.clipvault.android.ui

/** Pixel metadata only: no Clip models, text payloads, or Views are held here. */
class HeightIndex(val count: Int, val estimate: Int) {
    init {
        require(count >= 0)
        require(estimate > 0)
    }

    // Fenwick prefix sums keep far scroll lookup logarithmic after learning variable heights.
    private val deltas = LongArray(count + 1)
    private val measured = mutableMapOf<Int, Int>()
    data class Anchor(val index: Int, val offset: Int)
    val totalHeight: Int get() = offsetOf(count)

    fun offsetOf(index: Int): Int {
        require(index in 0..count)
        var cursor = index
        var height = index.toLong() * estimate
        while (cursor > 0) {
            height += deltas[cursor]
            cursor -= cursor and -cursor
        }
        return height.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** Returns -1 for no rows, otherwise clamps overscroll to a valid row. */
    fun indexAt(offset: Int): Int {
        if (count == 0) return -1
        val target = offset.coerceAtLeast(0).toLong()
        var row = 0
        var prefix = 0L
        var step = Integer.highestOneBit(count)
        while (step != 0) {
            val next = row + step
            if (next <= count) {
                val candidate = prefix + deltas[next] + (next and -next).toLong() * estimate
                if (candidate <= target) {
                    row = next
                    prefix = candidate
                }
            }
            step = step ushr 1
        }
        return row.coerceAtMost(count - 1)
    }

    /** Returns the pixel delta; callers preserve the anchor when rows above it change. */
    fun updateHeight(index: Int, height: Int): Int {
        require(index in 0 until count)
        require(height > 0)
        val previous = measured[index] ?: estimate
        val delta = height - previous
        if (delta == 0) return 0
        if (height == estimate) measured.remove(index) else measured[index] = height
        var cursor = index + 1
        while (cursor <= count) {
            deltas[cursor] += delta.toLong()
            cursor += cursor and -cursor
        }
        return delta
    }

    fun anchorAt(scrollY: Int): Anchor {
        val index = indexAt(scrollY)
        if (index < 0) return Anchor(-1, 0)
        val offset = (scrollY.toLong() - offsetOf(index)).coerceIn(0, (measured[index] ?: estimate).toLong() - 1)
        return Anchor(index, offset.toInt())
    }

    fun offsetFor(anchor: Anchor): Int {
        if (count == 0 || anchor.index < 0) return 0
        val index = anchor.index.coerceAtMost(count - 1)
        val within = anchor.offset.coerceIn(0, (measured[index] ?: estimate) - 1)
        return (offsetOf(index).toLong() + within).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}

/** A bounded contiguous row window with an overscan page around the viewport. */
class HistoryWindow(private val heights: HeightIndex) {
    fun range(scrollY: Int, viewport: Int, pageSize: Int = 64, maxPages: Int = 3): IntRange {
        require(pageSize > 0 && maxPages > 0)
        if (heights.count == 0) return IntRange.EMPTY
        val budget = (pageSize.toLong() * maxPages).coerceAtMost(heights.count.toLong()).toInt()
        val firstVisible = heights.indexAt(scrollY)
        val bottom = (scrollY.coerceAtLeast(0).toLong() + viewport.coerceAtLeast(1) - 1)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val lastVisible = heights.indexAt(bottom)
        val requiredLast = minOf(lastVisible.toLong(), firstVisible.toLong() + budget - 1).toInt()
        val preferred = ((firstVisible / pageSize - maxPages / 2).coerceAtLeast(0).toLong() * pageSize)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val start = maxOf(preferred, requiredLast - budget + 1).coerceIn(0, heights.count - budget)
        return start until start + budget
    }
}
