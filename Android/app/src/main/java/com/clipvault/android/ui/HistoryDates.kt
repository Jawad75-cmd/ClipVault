package com.clipvault.android.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Local calendar dates, independent of device locale, calendar and 12/24-hour preferences. */
object HistoryDates {
    private val time = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val date = DateTimeFormatter.ofPattern("dd/MM/yy", Locale.US)

    fun format(createdAt: Long, arabic: Boolean, now: Long = System.currentTimeMillis()): String {
        val zone = ZoneId.systemDefault()
        val local = Instant.ofEpochMilli(createdAt).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return when (local.toLocalDate()) {
            today -> time.format(local)
            today.minusDays(1) -> if (arabic) "أمس" else "Yesterday"
            else -> date.format(local)
        }
    }

    fun nextDayDelay(now: Long = System.currentTimeMillis()): Long {
        val local = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
        return (local.toLocalDate().plusDays(1).atStartOfDay(local.zone).toInstant().toEpochMilli() - now + 100).coerceAtLeast(100)
    }
}
