package com.clipvault.android

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.os.Bundle
import com.clipvault.android.data.ClipStore
import java.time.Instant
import java.util.UUID

/** Runs only in a separate application ID; never opens the user's normal history or peers. */
class BatchOneInstrumentation : Instrumentation() {
    private var suiteArguments = Bundle()
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); suiteArguments = arguments ?: Bundle(); start() }
    override fun onStart() {
        when (suiteArguments.getString("suite")) {
            "five-fix-commit" -> { FiveFixCommitInstrumentation().runSuite(this); return }
            "batch-two" -> { BatchTwoInstrumentation().runSuite(this, suiteArguments); return }
            "batch-three-data" -> { BatchThreeDataInstrumentation().runSuite(this, suiteArguments); return }
            "batch-three-ui" -> { BatchThreeUiInstrumentation().runSuite(this, suiteArguments); return }
            "batch-three-lifecycle" -> { BatchThreeLifecycleInstrumentation().runSuite(this, suiteArguments); return }
        }
        val result = Bundle()
        try {
            check(targetContext.packageName == "com.clipvault.android.batchonetest") { "Refusing to test in the normal application" }
            val store = ClipStore.open(targetContext)
            val db = store.writableDatabase
            db.delete("clips", null, null); db.delete("peer_tombstones", null, null)
            val ids = List(1000) { UUID.randomUUID().toString() }
            db.beginTransaction()
            try {
                ids.forEachIndexed { index, id ->
                    db.insertOrThrow("clips", null, ContentValues().apply {
                        put("id", id); put("kind", "Text"); put("content", "batch-one-$index")
                        put("created_at", 1L); put("updated_at", "2020-01-01T00:00:00Z"); put("sort_order", 1000L-index)
                    })
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            check(store.reorderItem(ids[0], ids[5]))
            check(Instant.parse(store.get(ids[0])!!.updatedAt).toEpochMilli() <= System.currentTimeMillis()+5) { "reorder created a group-size future timestamp" }
            var previous = Instant.parse(store.get(ids[0])!!.updatedAt)
            fun advanced(label: String) {
                val current = Instant.parse(store.get(ids[0])!!.updatedAt)
                check(current.isAfter(previous.plusMillis(1))) { "$label did not supersede previous version" }; previous = current
            }
            store.togglePin(ids[0]); advanced("pin after reorder")
            store.setDeleted(ids[0], true); advanced("Trash after reorder")
            store.setDeleted(ids[0], false); advanced("restore after reorder")
            val legacy = Instant.now().plusSeconds(100)
            db.execSQL("UPDATE clips SET updated_at=? WHERE id=?", arrayOf(legacy.toString(),ids[0]))
            previous = legacy
            store.togglePin(ids[0]); advanced("pin after legacy future timestamp")
            store.setDeleted(ids[0], true); advanced("delete after legacy future timestamp")
            store.saveText("batch-one-0"); advanced("restore duplicate with legacy future timestamp")
            store.trashAll("Text"); advanced("bulk Trash")
            store.restoreAllTrash(); advanced("bulk restore")
            val stalePeer = store.peerSnapshot { true }.single { it.id == ids[0] }
            store.purge(ids[0])
            val tomb = db.rawQuery("SELECT updated_at FROM peer_tombstones WHERE id=?",arrayOf(ids[0])).use { it.moveToFirst(); Instant.parse(it.getString(0)) }
            check(tomb.isAfter(previous.plusMillis(1)))
            check(!store.applyPeer(stalePeer,null,true) && store.get(ids[0]) == null) { "purged item resurrected" }
            val other = ids[1]
            db.execSQL("UPDATE clips SET updated_at=? WHERE id=?", arrayOf(legacy.plusSeconds(1).toString(),other))
            store.clearTrash() // Active rows are preserved.
            check(store.get(other) != null)
            store.trashAll("Text")
            val beforeClear = Instant.parse(store.get(other)!!.updatedAt)
            store.clearTrash()
            val cleared = db.rawQuery("SELECT updated_at FROM peer_tombstones WHERE id=?",arrayOf(other)).use { it.moveToFirst(); Instant.parse(it.getString(0)) }
            check(cleared.isAfter(beforeClear.plusMillis(1))) { "bulk purge decreased the version" }
            result.putString("stream", "PASS: real Android SQLite reorder, pin, Trash, restore, duplicate restore, legacy future versions and permanent/bulk deletion\n")
            finish(Activity.RESULT_OK,result)
        } catch (error: Throwable) {
            result.putString("stream", "FAIL: ${error.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED,result)
        }
    }
}
