package com.clipvault.android.ui

/** Main-thread operation gate: invalidating work also clears its visible busy state. */
class OperationState {
    var generation: Long = 0
        private set
    var active: Boolean = false
        private set

    fun begin(): Long {
        generation++
        active = true
        return generation
    }

    fun accepts(token: Long): Boolean = active && token == generation

    fun cancel() {
        generation++
        active = false
    }

    fun finish(token: Long): Boolean {
        if (!accepts(token)) return false
        active = false
        return true
    }
}

/** Coalesces store notifications without losing them while any gesture is busy. */
class DeferredItemChanges {
    var dirty: Boolean = false
        private set

    fun markDirty() { dirty = true }

    fun drainIfUnblocked(draggingOrder: Boolean, dragSelecting: Boolean, settlingReorder: Boolean, otherBusy: Boolean = false): Boolean {
        if (!dirty || draggingOrder || dragSelecting || settlingReorder || otherBusy) return false
        dirty = false
        return true
    }
}

/** Only identifiers cross recreation; the caller reloads payloads after consuming the result. */
class PendingExportState {
    data class Snapshot(val operationId: Long, val ids: List<String>)
    private var nextId = 0L
    private var pending: Snapshot? = null

    fun begin(ids: Collection<String>): Long {
        val operationId = ++nextId
        val distinct = ids.distinct()
        pending = distinct.takeIf { it.isNotEmpty() }?.let { Snapshot(operationId, it) }
        return operationId
    }

    fun snapshot(): Snapshot? = pending?.let { it.copy(ids = it.ids.toList()) }

    fun restore(operationId: Long, ids: Collection<String>) {
        nextId = maxOf(nextId, operationId)
        val distinct = ids.distinct()
        pending = distinct.takeIf { operationId > 0 && it.isNotEmpty() }?.let { Snapshot(operationId, it) }
    }

    /** Clear before starting I/O so repeated Activity results cannot start the same export again. */
    fun consume(): Snapshot? = pending.also { pending = null }

    fun cancel() { pending = null }
}
