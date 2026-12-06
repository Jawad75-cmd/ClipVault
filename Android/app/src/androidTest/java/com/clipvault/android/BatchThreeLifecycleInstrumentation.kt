package com.clipvault.android

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.clipvault.android.data.ClipStore
import com.clipvault.android.ui.DeferredItemChanges
import com.clipvault.android.ui.MainActivity
import com.clipvault.android.ui.OperationState
import com.clipvault.android.ui.PendingExportState
import com.clipvault.android.util.ApplicationImports
import com.clipvault.android.util.Preferences
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Isolated real-Activity recreation; no pairing, external picker, or normal application data. */
class BatchThreeLifecycleInstrumentation {
    fun runSuite(runner: Instrumentation, arguments: Bundle) {
        val result = Bundle()
        val context = runner.targetContext
        var current: MainActivity? = null
        var gate: GatedInput? = null
        val importedIds = mutableListOf<String>()
        try {
            check(context.packageName == "com.clipvault.android.batchonetest") { "Isolated application required" }
            Preferences.setPeerEnabled(context, false)
            Preferences.setLanguage(context, "en")
            context.getSharedPreferences("clipvault_import_results", 0).edit().clear().commit()
            verifyStartupFailure(context)
            val store = ClipStore.open(context)
            current = runner.startActivitySync(Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }) as MainActivity
            val original = current
            val payload = ByteArray(131089) { (it % 251).toByte() }
            gate = GatedInput(payload)
            val filename = "lifecycle-${UUID.randomUUID()}.bin"
            val job = ApplicationImports.submit(original, listOf(ApplicationImports.Source(gate, filename, "application/octet-stream")), null)
            check(gate.started.await(10, TimeUnit.SECONDS)) { "Import did not reach source stream" }
            var refreshToken = -1L
            var exportSnapshot: PendingExportState.Snapshot? = null
            runner.runOnMainSync {
                field("activeShareJobId").set(original, job)
                val pending = field("pendingExport").get(original) as PendingExportState
                pending.begin(listOf("fixture-a", "fixture-b"))
                exportSnapshot = pending.snapshot()
                method("refreshAndSync").invoke(original)
                val operation = field("refreshOperation").get(original) as OperationState
                check(operation.active && field("refreshing").getBoolean(original))
                refreshToken = operation.generation
            }
            current = recreate(runner, original)
            val recreated = current
            runner.runOnMainSync {
                check(original.isDestroyed)
                val oldOperation = field("refreshOperation").get(original) as OperationState
                check(!oldOperation.active && !oldOperation.finish(refreshToken))
                check(!field("refreshing").getBoolean(original))
                check(field("activeShareJobId").get(recreated) == job) { "Import ID lost during recreation" }
                val restored = field("pendingExport").get(recreated) as PendingExportState
                check(restored.snapshot() == exportSnapshot) { "Export IDs lost during Activity recreation" }
                check(restored.consume() == exportSnapshot && restored.consume() == null)
                method("refreshAndSync").invoke(recreated)
                check((field("refreshOperation").get(recreated) as OperationState).active) { "Refresh stuck after recreation" }
                method("cancelRefreshState").invoke(recreated)
                check(!field("refreshing").getBoolean(recreated))
                verifyDeferredIntegration(recreated)
            }
            gate.release.countDown()
            // Querying store while the gated import owns it would block this test thread.
            check(gate.closed.await(10, TimeUnit.SECONDS)) { "Application import did not close its source" }
            await("imported file missing") { store.list("Files", search = filename, limit = 10).isNotEmpty() }
            val rows = store.list("Files", search = filename, limit = 10)
            importedIds.addAll(rows.map { it.id })
            check(rows.size == 1) { "Import was duplicated by recreation" }
            check(File(requireNotNull(rows.single().path)).readBytes().contentEquals(payload)) { "Imported bytes differ" }
            await("new Activity did not consume application import result") {
                var consumed = false
                runner.runOnMainSync { consumed = field("activeShareJobId").get(recreated) == null }
                consumed
            }
            check(ApplicationImports.consume(context, job) == null) { "Import completion was consumed twice" }
            current = recreate(runner, recreated)
            check(store.list("Files", search = filename, limit = 10).size == 1) { "Second recreation repeated import" }
            current = verifyDocumentExports(runner, current, importedIds)
            verifyPinCompletionDrain(runner, current)
            verifyDeferredPolicy()
            result.putString("stream", "PASS: real Activity recreation during gated application-owned file import; exact bytes, one imported row, closed source, durable completion consumed once; Activity export IDs restored and consumed once; refresh cancellation/restart; deferred item integration and policy.\n" +
                "PASS: real DocumentsProvider export after Activity recreation: file bytes, missing item partial count, duplicate result, cancellation then restart, unavailable directory failure.\n" +
                "LIMITS: application import submitted directly (not a shared-URI grant); document result delivered reflectively to real Activity callback (no external picker UI); gesture state driven reflectively (no touch/animation/performance claim).\n")
            runner.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", "FAIL: ${error.stackTraceToString()}\n")
            runner.finish(Activity.RESULT_CANCELED, result)
        } finally {
            gate?.release?.countDown()
            current?.let { activity -> runner.runOnMainSync { if (!activity.isDestroyed) activity.finish() } }
            if (importedIds.isNotEmpty()) runCatching {
                val store = ClipStore.open(context)
                importedIds.forEach(store::purge)
            }
        }
    }

    private fun verifyDocumentExports(runner: Instrumentation, activity: MainActivity, cleanupIds: MutableList<String>): MainActivity {
        val store = ClipStore.open(runner.targetContext)
        val fixture = File(runner.targetContext.cacheDir, "batch-three-export-fixture")
        val providerTrace = File(runner.targetContext.cacheDir, "batch-three-export-trace.txt").apply { writeText("") }
        val diagnostics = File(runner.targetContext.cacheDir, "batch-three-lifecycle-diagnostics.txt").apply { writeText("") }
        fun record(message: String) { diagnostics.appendText(message + "\n") }
        fixture.deleteRecursively(); check(fixture.mkdirs())
        val payload = byteArrayOf(0, 127, -128, -1, 42)
        val keep = store.importSource(ByteArrayInputStream(payload), "kept.bin", "application/octet-stream")
        val secondPayload = ByteArray(65545) { (it % 239).toByte() }
        val second = store.importSource(ByteArrayInputStream(secondPayload), "second.bin", "application/octet-stream")
        val removed = store.importSource(ByteArrayInputStream(byteArrayOf(8, 9)), "removed.bin", "application/octet-stream")
        cleanupIds.add(keep.id)
        cleanupIds.add(second.id)
        runner.runOnMainSync {
            (field("pendingExport").get(activity) as PendingExportState).begin(listOf(keep.id, second.id, removed.id))
        }
        store.purge(removed.id)
        val recreated = recreate(runner, activity)
        record("Sources: " + listOf(keep, second).joinToString { clip ->
            val source = clip.path?.let(::File)
            "${clip.id}:${clip.content}:exists=${source?.exists()}:bytes=${source?.length()}"
        } + "; removedStillPresent=${store.get(removed.id) != null}")
        val tree = DocumentsContract.buildTreeDocumentUri(runner.targetContext.packageName + ".batchthree.documents", "root")
        val resultMethod = MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Intent::class.java).apply { isAccessible = true }
        fun deliver(code: Int, uri: android.net.Uri? = tree) = runner.runOnMainSync {
            record("Deliver result=$code uri=$uri alive=${!recreated.isDestroyed && !recreated.isFinishing} pending=${(field("pendingExport").get(recreated) as PendingExportState).snapshot()}")
            resultMethod.invoke(recreated, 818, code, uri?.let { Intent().setData(it) })
            record("Delivered pending=${(field("pendingExport").get(recreated) as PendingExportState).snapshot()}")
        }
        fun awaitFeedback(expected: String) {
            val observed = linkedSetOf<String>()
            try {
                await("Expected export feedback '$expected'") {
                    var text = ""
                    runner.runOnMainSync { text = viewText(field("toastView").get(recreated) as? View) }
                    if (observed.add(text)) record("Observed feedback: '$text'")
                    text.contains(expected)
                }
                record("Matched feedback '$expected'")
            } catch (error: Throwable) {
                val files = fixture.listFiles()?.joinToString { "${it.name}:${it.length()} bytes" } ?: "<no directory>"
                record("Output files: $files")
                val provider = if (providerTrace.exists()) providerTrace.readText() else "<no provider trace>"
                throw IllegalStateException("${error.message}; observed=$observed; files=$files\n" +
                    diagnostics.readText().takeLast(12000) + "\nProvider operations:\n" + provider.takeLast(12000), error)
            }
        }
        deliver(Activity.RESULT_OK)
        awaitFeedback("Saved 2 of 3 items")
        val saved = File(fixture, "kept.bin")
        check(saved.readBytes().contentEquals(payload)) { "Export after recreation changed file bytes" }
        check(File(fixture, "second.bin").readBytes().contentEquals(secondPayload)) { "Second exported file differs" }
        check(fixture.listFiles()?.size == 2 && !File(fixture, "removed.bin").exists())
        deliver(Activity.RESULT_OK)
        awaitFeedback("No pending files to save")
        check(fixture.listFiles()?.size == 2) { "Repeated result duplicated output" }
        runner.runOnMainSync { (field("pendingExport").get(recreated) as PendingExportState).begin(listOf(keep.id)) }
        deliver(Activity.RESULT_CANCELED, null)
        runner.runOnMainSync { check((field("pendingExport").get(recreated) as PendingExportState).snapshot() == null) }
        check(fixture.listFiles()?.size == 2) { "Cancellation wrote output" }
        runner.runOnMainSync { (field("pendingExport").get(recreated) as PendingExportState).begin(listOf(keep.id)) }
        deliver(Activity.RESULT_OK)
        awaitFeedback("Saved 1 items")
        check(File(fixture, "kept (2).bin").readBytes().contentEquals(payload)) { "New export after cancellation failed" }
        check(fixture.listFiles()?.size == 3)
        runner.runOnMainSync { (field("pendingExport").get(recreated) as PendingExportState).begin(listOf(keep.id)) }
        val missingTree = DocumentsContract.buildTreeDocumentUri(runner.targetContext.packageName + ".batchthree.documents", "root/unavailable")
        deliver(Activity.RESULT_OK, missingTree)
        awaitFeedback("Could not save the selected files")
        check(fixture.listFiles()?.size == 3) { "Unavailable directory produced output" }
        fixture.deleteRecursively()
        return recreated
    }

    private fun viewText(view: View?): String = when (view) {
        is TextView -> view.text.toString()
        is ViewGroup -> (0 until view.childCount).joinToString(" ") { viewText(view.getChildAt(it)) }
        else -> ""
    }

    private fun verifyStartupFailure(context: Context) {
        // This suite owns the isolated process. Clear only its singleton to exercise constructor failure.
        val instance = ClipStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val previous = instance.get(null)
        val closed = AtomicBoolean(false)
        val source = object : ByteArrayInputStream(byteArrayOf(1)) {
            override fun close() { closed.set(true); super.close() }
        }
        val failureContext = object : ContextWrapper(context) {
            private var calls = 0
            override fun getApplicationContext(): Context {
                if (++calls > 1) error("intentional store startup failure")
                return this
            }
        }
        instance.set(null, null)
        try {
            val id = ApplicationImports.submit(failureContext, listOf(ApplicationImports.Source(source, "startup-failure.bin", null)), null)
            var completion: ApplicationImports.Result? = null
            await("startup failure did not produce a completion") {
                completion = ApplicationImports.consume(context, id)
                completion != null
            }
            check(closed.get()) { "Startup failure leaked source" }
            check(completion?.saved == 0 && completion?.total == 1)
            check(completion?.error?.contains("intentional store startup failure") == true)
        } finally { instance.set(null, previous) }
    }

    private fun recreate(runner: Instrumentation, original: MainActivity): MainActivity {
        val resumed = CountDownLatch(1)
        val replacement = AtomicReference<MainActivity>()
        val app = original.application
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {
                if (activity is MainActivity && activity !== original) { replacement.set(activity); resumed.countDown() }
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        runner.runOnMainSync { app.registerActivityLifecycleCallbacks(callbacks); original.recreate() }
        try {
            check(resumed.await(15, TimeUnit.SECONDS)) { "Replacement Activity did not resume" }
            runner.waitForIdleSync()
            return requireNotNull(replacement.get())
        } finally { runner.runOnMainSync { app.unregisterActivityLifecycleCallbacks(callbacks) } }
    }

    @Suppress("UNCHECKED_CAST")
    private fun verifyDeferredIntegration(activity: MainActivity) {
        val listener = field("onClipChange").get(activity) as (String) -> Unit
        val refresh = field("refreshAfterItems").get(activity) as Runnable
        for (blocker in listOf("draggingOrder", "dragSelecting", "settlingReorder")) {
            field(blocker).setBoolean(activity, true)
            listener("items"); listener("items")
            check(field("deferredItemRefresh").getBoolean(activity)) { "$blocker discarded incoming update" }
            refresh.run()
            check(field("deferredItemRefresh").getBoolean(activity)) { "$blocker drained update while busy" }
            field(blocker).setBoolean(activity, false)
            refresh.run()
            check(!field("deferredItemRefresh").getBoolean(activity)) { "$blocker did not drain update" }
        }
    }

    private fun verifyDeferredPolicy() {
        val changes = DeferredItemChanges()
        changes.markDirty(); changes.markDirty()
        check(!changes.drainIfUnblocked(true, false, false))
        check(!changes.drainIfUnblocked(false, true, false))
        check(!changes.drainIfUnblocked(false, false, true))
        check(changes.drainIfUnblocked(false, false, false))
        check(!changes.drainIfUnblocked(false, false, false))
    }

    private fun verifyPinCompletionDrain(runner: Instrumentation, activity: MainActivity) {
        val store = ClipStore.open(runner.targetContext)
        store.writableDatabase.delete("clips", null, null)
        repeat(3) { store.saveText("pin-drain-fixture-$it-${UUID.randomUUID()}") }
        runner.runOnMainSync {
            field("screen").set(activity, "Text")
            MainActivity::class.java.getDeclaredMethod("render", View::class.java, View::class.java)
                .apply { isAccessible = true }.invoke(activity, null, null)
        }
        await("Pin drain fixture did not load") {
            var ready = false
            runner.runOnMainSync { ready = (field("visibleCards").get(activity) as Map<*, *>).size == 3 }
            ready
        }
        runner.runOnMainSync {
            val id = (field("visibleCards").get(activity) as Map<*, *>).keys.first() as String
            MainActivity::class.java.getDeclaredMethod("movePinnedCards", List::class.java)
                .apply { isAccessible = true }.invoke(activity, listOf(id))
            (field("onClipChange").get(activity) as (String) -> Unit)("items")
            check(field("deferredItemRefresh").getBoolean(activity))
        }
        await("Pin completion did not automatically drain deferred incoming changes") {
            var drained = false
            runner.runOnMainSync { drained = !field("settlingReorder").getBoolean(activity) && !field("deferredItemRefresh").getBoolean(activity) }
            drained
        }
    }

    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun method(name: String) = MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { message }
            SystemClock.sleep(25)
        }
    }

    private class GatedInput(bytes: ByteArray) : InputStream() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        private val input = ByteArrayInputStream(bytes)
        override fun read(): Int { waitForRelease(); return input.read() }
        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            waitForRelease(); return input.read(buffer, offset, count)
        }
        private fun waitForRelease() {
            started.countDown()
            check(release.await(30, TimeUnit.SECONDS)) { "Timed out waiting for Activity recreation" }
        }
        override fun close() { input.close(); closed.countDown() }
    }
}
