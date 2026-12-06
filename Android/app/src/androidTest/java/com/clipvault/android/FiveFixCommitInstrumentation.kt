package com.clipvault.android

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.clipvault.android.data.ClipStore
import com.clipvault.android.data.PeerClip
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID

/** Isolated database only: exercise cancellation after payload preparation, before SQLite commitment. */
class FiveFixCommitInstrumentation {
    fun runSuite(runner: Instrumentation) {
        val result = Bundle()
        try {
            val context = runner.targetContext
            check(context.packageName == "com.clipvault.android.batchonetest")
            val store = ClipStore.open(context)
            val staged = File(context.cacheDir, "five-fix-commit.bin").apply { writeText("complete fixture") }
            val item = PeerClip(UUID.randomUUID().toString(), "File", "fixture.bin", false,
                false, false, 0, null, Instant.now().toString(), null)
            fun files() = context.filesDir.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toSet()
            val before = files()
            var reached = false
            try {
                store.applyPeer(item, staged, true) { _ ->
                    reached = true
                    check(files().minus(before).isNotEmpty()) { "guard did not follow payload preparation" }
                    throw IOException("Stopped before commitment")
                }
                error("Import accepted cancelled commitment")
            } catch (expected: IOException) {
                check(expected.message == "Stopped before commitment")
            }
            check(reached && store.get(item.id) == null)
            check(files().minus(before).isEmpty()) { "prepared payload was not cleaned" }
            check(store.applyPeer(item, staged, true) { commit -> commit() })
            check(store.get(item.id)?.path?.let { File(it).readText() } == "complete fixture")
            store.purge(item.id); staged.delete()
            result.putString("result", "PASS: cancelled final commit rejects row and cleans payload; permitted commit saves complete payload")
            runner.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("result", "FAIL: ${error.stackTraceToString()}")
            runner.finish(Activity.RESULT_CANCELED, result)
        }
    }
}
