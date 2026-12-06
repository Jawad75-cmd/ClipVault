package com.clipvault.android.data

import java.math.BigInteger

/** Descending integer ranks. Null bounds mean the start/end of a group. */
object SortRanks {
    fun between(higher: Long?, lower: Long?, count: Int): List<Long>? {
        require(count > 0)
        val high = higher?.toBigInteger() ?: (Long.MAX_VALUE.toBigInteger() + BigInteger.ONE)
        val low = lower?.toBigInteger() ?: (Long.MIN_VALUE.toBigInteger() - BigInteger.ONE)
        val step = (high - low).divide((count.toLong() + 1).toBigInteger())
            .let { if (higher == null || lower == null) it.min(1024.toBigInteger()) else it }
        if (step < BigInteger.ONE) return null
        val start = if (higher == null && lower != null) low + step * count.toBigInteger() else high - step
        return (0 until count).map { index ->
            val value = start - step * index.toBigInteger()
            // Android sends the negated rank on the peer wire; MIN_VALUE cannot be negated.
            if (value <= Long.MIN_VALUE.toBigInteger() || value > Long.MAX_VALUE.toBigInteger()) return null
            value.toLong()
        }
    }
}
