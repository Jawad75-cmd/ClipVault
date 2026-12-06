package com.clipvault.android

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import com.clipvault.android.data.ClipStore
import com.clipvault.android.ui.MainActivity
import com.clipvault.android.util.Preferences
import java.io.File
import java.util.Collections

/** Synthetic isolated histories, actual Views/SQLite/frame timings. No production peers or history. */
class BatchThreeUiInstrumentation {
    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun await(label: String, timeout: Long = 30000, test: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + timeout
        while (!test()) { check(SystemClock.uptimeMillis() < until) { "Timed out: $label" }; Thread.sleep(30) }
    }
    fun runSuite(runner: Instrumentation, arguments: Bundle) {
        val result = Bundle()
        val context = runner.targetContext
        var activity: MainActivity? = null
        val reports = mutableListOf<String>()
        val baseline = arguments.getString("baseline") == "true"
        val framesThread = HandlerThread("ClipVaultFixtureFrames").apply { start() }
        try {
            check(context.packageName == "com.clipvault.android.batchonetest")
            check(android.os.Build.MODEL == "SM-G770F")
            Preferences.setPeerEnabled(context, false)
            val store = ClipStore.open(context)
            val png = File(context.cacheDir, "fixture-pixel.png")
            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).let { bitmap ->
                png.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            for (count in if (baseline) listOf(1000) else listOf(1000, 10000)) for (kind in listOf("Text", "Image")) {
                val db = store.writableDatabase
                db.delete("clips", null, null)
                db.beginTransaction()
                try {
                    repeat(count) { index -> db.insertOrThrow("clips", null, ContentValues().apply {
                        put("id", "ui-$kind-$count-$index"); put("kind", kind)
                        put("content", if (kind == "Text") "row-$index " + "Arabic عربي English text ".repeat(100) else "image-$index.png")
                        if (kind == "Image") { put("file_path", png.absolutePath); put("mime", "image/png") }
                        put("is_pinned", if(!baseline && index==0) 1 else 0)
                        put("created_at", 1L); put("updated_at", "2020-01-01T00:00:00Z"); put("sort_order", (count-index).toLong()*1024)
                    }) }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                val queryStart = SystemClock.elapsedRealtimeNanos()
                val rows = if (baseline) store.list(kind, limit = Int.MAX_VALUE, textPreview = true) else store.listPage(kind, limit = 192)
                val queryMs = (SystemClock.elapsedRealtimeNanos()-queryStart)/1_000_000.0
                check(rows.size == if (baseline) count else minOf(192, count))
                val start = SystemClock.uptimeMillis()
                activity = runner.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                val current = activity
                runner.runOnMainSync {
                    if (kind == "Image") {
                        field("screen").set(current, "Pictures")
                        MainActivity::class.java.getDeclaredMethod("render", View::class.java, View::class.java).apply { isAccessible = true }.invoke(current, null, null)
                    }
                }
                fun cardCount(): Int { var n = 0; runner.runOnMainSync { n = (field("visibleCards").get(current) as Map<*, *>).size }; return n }
                await("initial cards", 60000) { cardCount() >= if (baseline) count else 192 }
                val displayMs = SystemClock.uptimeMillis() - start
                runner.waitForIdleSync()
                if (!baseline) check(cardCount() <= 192)
                if (!baseline) {
                    val firstId = "ui-$kind-$count-0"
                    val testScroll = field("scrollHost").get(current) as ScrollView
                    fun liveIds(): Set<String> {
                        var ids = emptySet<String>()
                        runner.runOnMainSync { ids = (field("visibleCards").get(current) as Map<*, *>).keys.map { it as String }.toSet() }
                        return ids
                    }
                    fun windowIdle(): Boolean {
                        var idle = false
                        runner.runOnMainSync {
                            val page = testScroll.tag
                            idle = page != null && !page.javaClass.getDeclaredField("loading").apply { isAccessible = true }.getBoolean(page) &&
                                (field("visibleCards").get(current) as Map<*, *>).size == 192
                        }
                        return idle
                    }
                    fun returnToTop() {
                        runner.runOnMainSync { testScroll.scrollTo(0,0) }
                        await("top window") { firstId in liveIds() && windowIdle() }
                    }
                    await("initial window idle") { windowIdle() }
                    val beforeClamp = liveIds()
                    try {
                        runner.runOnMainSync {
                            field("dragSelecting").setBoolean(current,true)
                            testScroll.scrollTo(0,Int.MAX_VALUE)
                            val bounds = MainActivity::class.java.getDeclaredMethod("historyLoadedScrollBounds",ScrollView::class.java)
                                .apply { isAccessible = true }.invoke(current,testScroll) as IntRange
                            check(testScroll.scrollY in bounds) { "Active selection exposed an unloaded spacer" }
                            check((field("visibleCards").get(current) as Map<*, *>).keys.toSet() == beforeClamp) { "Active selection changed live row identities" }
                        }
                    } finally { runner.runOnMainSync { field("dragSelecting").setBoolean(current,false) } }
                    await("release rewindows frozen selection") { liveIds() != beforeClamp && windowIdle() }
                    returnToTop()

                    runner.runOnMainSync {
                        MainActivity::class.java.getDeclaredMethod("toggleSelected",String::class.java).apply { isAccessible = true }.invoke(current,firstId)
                        val pins = field("selectedPinState").get(current) as Map<*, *>
                        check(pins[firstId] == true) { "Pinned selected row has no retained pin metadata" }
                        testScroll.scrollTo(0,testScroll.getChildAt(0).height/2)
                    }
                    try {
                        await("pinned selection leaves row window") { firstId !in liveIds() && windowIdle() }
                        runner.runOnMainSync {
                            check((field("selectedPinState").get(current) as Map<*, *>)[firstId] == true) { "Offwindow selection lost its pinned state" }
                            val descriptions = java.util.ArrayList<View>()
                            (field("floatingSelectionNavigation").get(current) as View).findViewsWithText(descriptions,"Unpin",View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                            (field("floatingSelectionNavigation").get(current) as View).findViewsWithText(descriptions,"إلغاء التثبيت",View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                            check(descriptions.isNotEmpty()) { "Offwindow pinned selection did not retain Unpin action" }
                        }
                    } finally {
                        runner.runOnMainSync {
                            (field("selected").get(current) as MutableSet<*>).clear()
                            MainActivity::class.java.getDeclaredMethod("highlightSelection").apply { isAccessible = true }.invoke(current)
                            MainActivity::class.java.getDeclaredMethod("refreshSelectionBar").apply { isAccessible = true }.invoke(current)
                        }
                    }
                    returnToTop()

                    var source: LinearLayout? = null
                    var sourceId = ""
                    var targetId = ""
                    runner.runOnMainSync {
                        val visible = (field("visibleCards").get(current) as Map<*, *>).values.map { it as LinearLayout }
                            .filter { !(it.tag as com.clipvault.android.data.Clip).pinned && it.getGlobalVisibleRect(android.graphics.Rect()) }
                        check(visible.size >= 2)
                        source = visible[0]
                        sourceId = (visible[0].tag as com.clipvault.android.data.Clip).id
                        targetId = (visible[1].tag as com.clipvault.android.data.Clip).id
                        field("draggingOrder").setBoolean(current,true)
                        field("dragSourceId").set(current,sourceId)
                        field("dragSourceView").set(current,source)
                        field("dragTargetId").set(current,targetId)
                    }
                    val previous = store.get(sourceId)!!
                    val held = java.util.concurrent.CountDownLatch(1)
                    val release = java.util.concurrent.CountDownLatch(1)
                    val gateHeld = java.util.concurrent.atomic.AtomicBoolean(false)
                    val returned = java.util.concurrent.CountDownLatch(1)
                    val heartbeat = java.util.concurrent.CountDownLatch(1)
                    val animated = java.util.concurrent.CountDownLatch(1)
                    val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
                    val finishCallNanos = java.util.concurrent.atomic.AtomicLong()
                    val gate = Thread {
                        synchronized(store) {
                            gateHeld.set(true);held.countDown()
                            try { release.await(10,java.util.concurrent.TimeUnit.SECONDS) } finally { gateHeld.set(false) }
                        }
                    }.apply { isDaemon = true;start() }
                    val observer = android.view.ViewTreeObserver.OnPreDrawListener {
                        if(gateHeld.get() && kotlin.math.abs(source!!.translationY)>0.5f) animated.countDown()
                        true
                    }
                    try {
                        check(held.await(2,java.util.concurrent.TimeUnit.SECONDS)) { "Store gate did not start" }
                        runner.runOnMainSync { current.window.decorView.viewTreeObserver.addOnPreDrawListener(observer) }
                        val started = SystemClock.uptimeMillis()
                        Handler(android.os.Looper.getMainLooper()).post {
                            val callStarted=SystemClock.elapsedRealtimeNanos()
                            try {
                                MainActivity::class.java.getDeclaredMethod("finishReorder",Boolean::class.javaPrimitiveType)
                                    .apply { isAccessible = true }.invoke(current,true)
                                Handler(android.os.Looper.getMainLooper()).post { heartbeat.countDown() }
                            } catch(error: Throwable) { failure.set(error) }
                            finally { finishCallNanos.set(SystemClock.elapsedRealtimeNanos()-callStarted);returned.countDown() }
                        }
                        check(returned.await(2,java.util.concurrent.TimeUnit.SECONDS)) { "finishReorder blocked UI behind the store monitor" }
                        failure.get()?.let { throw it }
                        check(heartbeat.await(2,java.util.concurrent.TimeUnit.SECONDS) && gateHeld.get()) { "Main-thread heartbeat did not run while the store was blocked" }
                        if(android.animation.ValueAnimator.areAnimatorsEnabled()) {
                            check(animated.await(2,java.util.concurrent.TimeUnit.SECONDS) && gateHeld.get()) { "Reorder card animation did not advance while store was blocked" }
                        }
                        runner.runOnMainSync { check(field("settlingReorder").getBoolean(current)) { "Reorder settled before its blocked commit" } }
                        reports.add("$kind rows=$count storeGateFinishCallMs=${finishCallNanos.get()/1_000_000.0} storeGateHeartbeatAndAnimationMs=${SystemClock.uptimeMillis()-started} heartbeatBeforeRelease=true reorderAnimationBeforeRelease=${animated.count==0L}")
                    } finally {
                        release.countDown()
                        gate.join(2000)
                        runner.runOnMainSync {
                            val viewObserver=current.window.decorView.viewTreeObserver
                            if(viewObserver.isAlive) viewObserver.removeOnPreDrawListener(observer)
                        }
                    }
                    await("blocked reorder commits and settles") {
                        var settled = false
                        runner.runOnMainSync { settled = !field("settlingReorder").getBoolean(current) }
                        settled && store.get(sourceId)!!.sortOrder != previous.sortOrder
                    }
                    check(java.time.Instant.parse(store.get(sourceId)!!.updatedAt).isAfter(java.time.Instant.parse(previous.updatedAt).plusMillis(1)))
                    await("post-reorder window idle") { windowIdle() }
                    returnToTop()
                    reports.add("$kind rows=$count activeSelectionClamp=PASS offwindowPinnedSelection=PASS backgroundReorderGate=PASS")
                }
                val frames = Collections.synchronizedList(mutableListOf<Long>())
                var dropped = 0
                val listener = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
                    frames.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION)); dropped += lost
                }
                runner.runOnMainSync { current.window.addOnFrameMetricsAvailableListener(listener, Handler(framesThread.looper)) }
                val scroll = field("scrollHost").get(current) as ScrollView
                var maximum = cardCount()
                for (step in listOf(8, 100)) {
                    repeat(80) {
                        runner.runOnMainSync { scroll.scrollBy(0, step) }
                        Thread.sleep(16)
                        maximum = maxOf(maximum, cardCount())
                    }
                }
                runner.runOnMainSync { current.window.removeOnFrameMetricsAvailableListener(listener) }
                runner.runOnMainSync {
                    if (!baseline) check((field("listHost").get(current) as LinearLayout).childCount <= 194)
                    scroll.scrollTo(0, Int.MAX_VALUE)
                }
                await("last row reachable") {
                    var found = false
                    runner.runOnMainSync { found = (field("visibleCards").get(current) as Map<*, *>).containsKey("ui-$kind-$count-${count-1}") }
                    found
                }
                if (!baseline) check(maximum <= 192) { "Unbounded live cards: $maximum" }
                val sorted = synchronized(frames) { frames.toList().sorted() }
                check(sorted.isNotEmpty()) { "No actual rendered frames captured (screen may be locked)" }
                fun percentile(fraction: Double) = sorted[((sorted.size-1)*fraction).toInt()]/1_000_000.0
                val heap = Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory()
                reports.add("$kind baseline=$baseline rows=$count queryRows=${rows.size} queryChars=${rows.sumOf { it.content.length }} queryMs=$queryMs displayMs=$displayMs maxLiveCards=$maximum frames=${sorted.size} droppedReports=$dropped frameP50Ms=${percentile(.5)} frameP95Ms=${percentile(.95)} frameMaxMs=${percentile(1.0)} heapBytes=$heap")
                runner.runOnMainSync { current.finish() }
                runner.waitForIdleSync()
                activity = null
            }
            result.putString("stream", "PASS: Batch Three bounded actual Android UI, far-scroll reachability and frame samples\n" + reports.joinToString("\n") + "\nSynthetic 16px shared-image fixture; programmatic slow/fast scroll frame samples exclude the far-jump reachability check; gated reorder uses programmatic drag state, not physical touch or 120Hz claim. Heap is process-wide, not per-query allocation.\n")
            runner.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", "FAIL: ${error.stackTraceToString()}\n" + reports.joinToString("\n"))
            runner.finish(Activity.RESULT_CANCELED, result)
        } finally {
            activity?.let { current -> runner.runOnMainSync { current.finish() } }
            framesThread.quitSafely()
        }
    }
}
