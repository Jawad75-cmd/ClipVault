package com.clipvault.android.peer

import java.io.File

/** Called before this process starts its first peer manager; no live peer job exists yet. */
internal object PeerStagingFiles {
    private val initialized = mutableSetOf<String>()
    @Synchronized fun cleanupAtProcessStart(cache: File) {
        val root = cache.canonicalFile
        if (!initialized.add(root.path)) return
        root.listFiles()?.forEach { candidate ->
            val owned = (candidate.name.startsWith("clipvault-peer-recv-") && candidate.name.endsWith(".bin")) ||
                (candidate.name.startsWith("clipvault-p2p-") && candidate.name.endsWith(".zip"))
            if (owned) runCatching {
                if (candidate.isFile && candidate.canonicalFile.parentFile == root) candidate.delete()
            }
        }
    }
}
