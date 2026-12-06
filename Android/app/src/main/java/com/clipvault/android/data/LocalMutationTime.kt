package com.clipvault.android.data

import java.time.Instant
import java.time.temporal.ChronoUnit

/** Local edits must exceed both legacy future versions and the Windows 1 ms tolerance. */
internal object LocalMutationTime {
    fun after(wallTime: Instant, previous: Iterable<String?>): String {
        val latest = previous.mapNotNull { value ->
            value?.let { runCatching { Instant.parse(it) }.getOrNull() }
        }.maxOrNull()
        val wall = wallTime.truncatedTo(ChronoUnit.MILLIS)
        return (if (latest == null) wall else maxOf(wall, latest.plusMillis(3)))
            .truncatedTo(ChronoUnit.MILLIS).toString()
    }
}
