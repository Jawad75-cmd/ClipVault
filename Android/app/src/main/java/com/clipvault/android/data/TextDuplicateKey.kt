package com.clipvault.android.data

/** Comparison only; stored content and synchronization digests remain unchanged. */
internal object TextDuplicateKey {
    fun normalize(text: String): String = buildString(text.length) {
        var pendingSpace = false
        for (character in text) {
            // Keep line breaks, tabs, case and punctuation significant.
            if (Character.getType(character) == Character.SPACE_SEPARATOR.toInt()) {
                pendingSpace = isNotEmpty()
                continue
            }
            if (pendingSpace) append(' ')
            append(character)
            pendingSpace = false
        }
    }
}
