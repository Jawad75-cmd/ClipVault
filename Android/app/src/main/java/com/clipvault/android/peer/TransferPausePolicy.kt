package com.clipvault.android.peer

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.AtomicMoveNotSupportedException
import java.util.UUID

/** Durable local receive policy. Metadata changes and a different source do not resume a payload. */
internal class TransferPausePolicy(private val file: File) {
    private val keys = linkedSetOf<String>()
    private var unreadable = false
    init {
        try {
            if (file.exists()) {
                require(file.length() <= 16 * 1024 * 1024) { "Pause store too large" }
                file.readLines().forEach { saved ->
                    val parts = saved.split('|')
                    require(parts.size == 3 && parts[1] in setOf("file", "folder", "image") && parts[2].length in 1..512)
                    UUID.fromString(parts[0]); keys.add(saved)
                }
            }
        } catch (_: Exception) { unreadable = true }
    }
    @Synchronized fun isPaused(id: String, kind: String, version: String): Boolean =
        kind in setOf("File", "Folder", "Image") && (unreadable || key(id, kind, version) in keys)
    @Synchronized fun block(id: String, kind: String, version: String) {
        if (kind !in setOf("File", "Folder", "Image")) return
        keys.add(key(id, kind, version)); persist()
    }
    @Synchronized fun clear() { keys.clear(); persist(); unreadable = false }
    @Synchronized fun manifestKeys(): List<String> = if (unreadable) listOf("*") else keys.take(2048)
    private fun persist() {
        file.parentFile!!.mkdirs()
        val temp = File.createTempFile("pause-", ".tmp", file.parentFile)
        try {
            temp.writeText(keys.joinToString("\n"))
            try { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } catch (error: IOException) { unreadable = true; throw error }
        finally { temp.delete() }
    }
    companion object {
        fun key(id: String, kind: String, version: String): String =
            UUID.fromString(id).toString() + "|" + kind.lowercase(java.util.Locale.ROOT) + "|" + version.lowercase(java.util.Locale.ROOT)
    }
}
