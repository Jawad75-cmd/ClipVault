package com.clipvault.android.util

import java.util.Locale

/** Human-readable binary units, using Long for multi-GB files. */
object ByteSizeFormatter {
    fun format(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB", "PB")
        var number = bytes.toDouble()
        var unit = -1
        while (number >= 1024.0 && unit < units.lastIndex) {
            number /= 1024.0
            unit++
        }
        val decimals = if (number >= 100) 0 else if (number >= 10) 1 else 2
        return String.format(Locale.US, "%.${decimals}f %s", number, units[unit])
    }
}
