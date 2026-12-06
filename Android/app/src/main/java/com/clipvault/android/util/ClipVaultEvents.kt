package com.clipvault.android.util

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/** In-process state for transfers and the Android foreground notification. */
object ClipVaultEvents {
    enum class State { ACTIVE, STOPPING, COMPLETE, CANCELLED, FAILED }

    data class Transfer(
        val direction: String, val kind: String, val bytes: Long, val total: Long,
        val elapsedMs: Long, val name: String, val peer: String, val transferId: String,
        val state: State = State.ACTIVE, val updatedAt: Long = 0, val rate: Double = 0.0,
        val batch: Long = 0, val completedAt: Long = 0
    ) {
        val fraction: Int get() = if (total <= 0) 100 else (bytes.coerceIn(0, total) * 100.0 / total).roundToInt()
        val bytesPerSecond: Long get() = if (SystemClock.elapsedRealtime() - updatedAt > 2000) 0 else rate.toLong()
        val label: String get() = "$name · $peer"
        val active: Boolean get() = state == State.ACTIVE || state == State.STOPPING
    }

    private val ui = Handler(Looper.getMainLooper())
    private val changeListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val transferListeners = CopyOnWriteArrayList<(Transfer) -> Unit>()
    private val transferLock = Any()
    private val rows = linkedMapOf<String, Transfer>()
    private var historyCleared = false
    private val historyRows = linkedMapOf<String, Transfer>()
    private val historyWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var historyFile: java.io.File? = null
    fun initializeHistory(context: android.content.Context) {
        synchronized(transferLock) {
            if (historyFile != null) return
            historyFile = java.io.File(context.applicationContext.filesDir, "transfer-history.json")
        }
        historyWorker.execute {
            val stored = runCatching { org.json.JSONArray(android.util.AtomicFile(historyFile!!).openRead().bufferedReader().use { it.readText() }) }.getOrNull()
            if (stored != null) synchronized(transferLock) {
                if (!historyCleared) for (i in 0 until stored.length()) runCatching {
                    val j = stored.getJSONObject(i)
                    val state = runCatching { State.valueOf(j.optString("state", "COMPLETE")) }.getOrDefault(State.COMPLETE)
                    if (state == State.ACTIVE || state == State.STOPPING) return@runCatching
                    val total = j.getLong("total").coerceAtLeast(0)
                    val row = Transfer(j.getString("direction"), j.optString("kind"),
                        j.optLong("bytes", if (state == State.COMPLETE) total else 0).coerceIn(0, total), total,
                        0, j.getString("name"), j.optString("peer"), j.getString("id"), state,
                        completedAt = j.optLong("completedAt", 0))
                    historyRows.putIfAbsent(row.transferId, row)
                }
            }
            changed("transfer_history")
        }
    }
    fun completedTransfers(): List<Transfer> = synchronized(transferLock) { historyRows.values.sortedByDescending { it.completedAt } }
    fun clearCompletedHistory() {
        synchronized(transferLock) {
            historyRows.clear()
            historyCleared = true
        }
        saveHistory()
        changed("transfer_history")
    }
    private fun saveHistory() {
        historyWorker.execute {
            val file = historyFile ?: return@execute
            val snapshot = completedTransfers()
            val json = org.json.JSONArray()
            for (row in snapshot) json.put(org.json.JSONObject().apply {
                put("id", row.transferId); put("direction", row.direction); put("kind", row.kind)
                put("name", row.name); put("peer", row.peer); put("total", row.total); put("completedAt", row.completedAt)
                put("state", row.state.name); put("bytes", row.bytes)
            })
            val atomic = android.util.AtomicFile(file)
            var output: java.io.FileOutputStream? = null
            try { output = atomic.startWrite(); output.write(json.toString().toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
            catch (error: Exception) { output?.let { atomic.failWrite(it) }; android.util.Log.w("ClipVault", "Could not save transfer history", error) }
        }
    }
    private var busy = false
    private var batch = 0L
    private val expire = Runnable {
        val removed = synchronized(transferLock) {
            !busy && rows.values.removeAll { !it.active && SystemClock.elapsedRealtime() - it.updatedAt >= 1_800_000 }
        }
        if (removed) changed("transfer_finished")
        scheduleExpiry()
    }

    val activeTransfer: Transfer?
        get() = synchronized(transferLock) { rows.values.lastOrNull { it.active } }

    fun transfers(): List<Transfer> = synchronized(transferLock) { rows.values.toList() }

    fun batchPercent(): Int? = synchronized(transferLock) {
        val current = rows.values.filter { it.batch == batch && (it.active || it.state == State.COMPLETE) }
        val total = current.sumOf { it.total.toDouble() }
        if (total <= 0) null else (current.sumOf { it.bytes.coerceIn(0, it.total).toDouble() } * 100 / total).roundToInt()
    }

    fun syncActivity(active: Boolean) {
        val changedState = synchronized(transferLock) {
            if (active == busy) false else {
                if (active) batch++
                busy = active
                true
            }
        }
        if (changedState) changed("sync_activity")
        scheduleExpiry()
    }

    fun listenChange(listener: (String) -> Unit) { changeListeners.add(listener) }
    fun stopChange(listener: (String) -> Unit) { changeListeners.remove(listener) }
    fun listenTransfer(listener: (Transfer) -> Unit) { transferListeners.add(listener) }
    fun stopTransfer(listener: (Transfer) -> Unit) { transferListeners.remove(listener) }
    fun changed(what: String) { ui.post { changeListeners.forEach { it(what) } } }

    fun progress(event: Transfer) {
        val updated = synchronized(transferLock) {
            val old = rows[event.transferId]
            if (old != null && (old.state != State.ACTIVE || event.bytes < old.bytes)) return
            if (old == null && event.bytes != 0L) return
            val now = SystemClock.elapsedRealtime()
            val interval = now - (old?.updatedAt ?: now)
            val instant = if (old != null && interval > 0) (event.bytes - old.bytes) * 1000.0 / interval else 0.0
            val rate = if (old == null || old.rate == 0.0 || interval > 2000) instant else old.rate * .65 + instant * .35
            event.copy(updatedAt = now, rate = rate, batch = old?.batch ?: batch).also {
                rows[event.transferId] = it
                val stale = rows.values.filterNot { row -> row.active }.sortedBy { row -> row.updatedAt }
                stale.take((rows.size - 200).coerceAtLeast(0)).forEach { row -> rows.remove(row.transferId) }
            }
        }
        ui.post { transferListeners.forEach { it(updated) } }
    }

    fun stopping(id: String) {
        synchronized(transferLock) {
            val row = rows[id] ?: return
            if (row.state != State.ACTIVE) return
            rows[id] = row.copy(state = State.STOPPING)
        }
        changed("transfer_finished")
    }

    fun finished(id: String, state: State) {
        if (state == State.ACTIVE || state == State.STOPPING) return
        synchronized(transferLock) {
            val row = rows[id] ?: return
            if (!row.active) return
            val finished = row.copy(state = state, updatedAt = SystemClock.elapsedRealtime(),
                bytes = if (state == State.COMPLETE) row.total else row.bytes, rate = 0.0,
                completedAt = System.currentTimeMillis())
            rows[id] = finished
            historyRows[id] = finished
        }
        saveHistory()
        changed("transfer_finished")
        scheduleExpiry()
    }

    fun cancelledByPeer(id: String) {
        val corrected = synchronized(transferLock) {
            val row = rows[id] ?: historyRows[id] ?: return
            if (row.state != State.FAILED) return
            val cancelled = row.copy(state = State.CANCELLED)
            rows[id] = cancelled
            if (historyRows.containsKey(id)) historyRows[id] = cancelled
            true
        }
        if (corrected) { saveHistory(); changed("transfer_finished") }
    }

    private fun scheduleExpiry() {
        synchronized(transferLock) {
            ui.removeCallbacks(expire)
            if (busy) return
            val oldest = rows.values.filterNot { it.active }.minOfOrNull { it.updatedAt } ?: return
            ui.postDelayed(expire, (oldest + 1_800_000 - SystemClock.elapsedRealtime()).coerceAtLeast(1))
        }
    }
}
