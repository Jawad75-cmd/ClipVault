package com.clipvault.android

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.os.Bundle
import android.os.SystemClock
import com.clipvault.android.data.ClipStore
import java.time.Instant

/** Runs only in the isolated application; never opens the user's history or peers. */
class BatchThreeDataInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() = runSuite(this, Bundle())
    fun runSuite(runner: Instrumentation, arguments: Bundle) {
        val targetContext = runner.targetContext
        val result = Bundle()
        try {
            check(targetContext.packageName == "com.clipvault.android.batchonetest")
            val store = ClipStore.open(targetContext)
            val db = store.writableDatabase
            val report = mutableListOf<String>()
            fun clear() { db.delete("clips",null,null); db.delete("peer_tombstones",null,null) }
            fun insert(id: String, rank: Long, kind: String = "Text", content: String = id) {
                db.insertOrThrow("clips",null,ContentValues().apply {
                    put("id",id);put("kind",kind);put("content",content);put("sort_order",rank)
                    put("created_at",1L);put("updated_at","2020-01-01T00:00:00Z")
                })
            }
            fun changes() = db.rawQuery("SELECT total_changes()",null).use { it.moveToFirst();it.getLong(0) }
            for(size in listOf(1000,10000)) {
                clear()
                db.beginTransaction()
                try { repeat(size) { insert("row-$it",(size-it)*1024L) };db.setTransactionSuccessful() }
                finally { db.endTransaction() }
                val before=changes();val started=SystemClock.elapsedRealtimeNanos()
                check(store.reorderItemChangedRows("row-0","row-500")==1)
                val elapsed=(SystemClock.elapsedRealtimeNanos()-started)/1_000_000.0
                check(changes()-before==1L)
                check(store.listPage("Text",offset=498,limit=4).map { it.id }==listOf("row-499","row-500","row-0","row-501"))
                val previous=Instant.parse(store.get("row-0")!!.updatedAt)
                check(store.reorderItemChangedRows("row-0","row-10")==1)
                check(Instant.parse(store.get("row-0")!!.updatedAt).isAfter(previous.plusMillis(1)))
                val unchanged=changes()
                check(store.reorderItemChangedRows("row-0","row-0")==0 && changes()==unchanged)
                report.add("$size rows: sparse reorder $elapsed ms, 1 changed row")
            }
            clear();insert("a",100);insert("b",99);insert("c",98);insert("d",97)
            val legacyFuture = Instant.now().plusSeconds(120)
            db.execSQL("UPDATE clips SET updated_at=? WHERE id='a'",arrayOf(legacyFuture.toString()))
            check(store.reorderItemChangedRows("a","b") in 1..128)
            check(Instant.parse(store.get("a")!!.updatedAt).isAfter(legacyFuture.plusMillis(1)))
            check(store.listPage("Text").map { it.id }==listOf("b","a","c","d"))
            clear();insert("a",100);insert("b",100);insert("c",100);insert("d",100)
            check(store.reorderItemChangedRows("a","c") in 1..128)
            check(store.listPage("Text").map { it.id }==listOf("b","c","a","d"))
            clear();repeat(1000) { insert("equal-%04d".format(it),100) }
            val unchanged=changes()
            check(store.reorderItemChangedRows("equal-0000","equal-0500")==0 && changes()==unchanged)
            clear()
            repeat(1000) { insert("search-$it",10000L-it,content=if(it==999) "x".repeat(10000)+"needle_%\\" else "row $it") }
            check(store.countFiltered("Text",query="needle_%\\")==1)
            val found=store.listPage("Text",query="needle_%\\",limit=20).single()
            check(found.id=="search-999" && found.content.length==351)
            check(store.get(found.id)!!.content.endsWith("needle_%\\"))
            val pages=(0..9).flatMap { store.listPage("Text",offset=it*100,limit=100) }
            check(pages.size==1000 && pages.map { it.id }.toSet().size==1000)
            insert("file",20000,"File");insert("folder",19000,"Folder");insert("image",18000,"Image")
            check(store.countFiltered("Files")==2 && store.countFiltered("Image")==1)
            check(store.reorderItem("file","folder") && !store.reorderItem("file","image"))
            val rank=store.get("file")!!.sortOrder
            store.togglePin("file");check(!store.reorderItem("file","folder"));store.togglePin("file")
            check(store.get("file")!!.sortOrder==rank)
            store.setDeleted("search-999",true)
            check(store.countFiltered("Text",query="needle_%\\")==0)
            check(store.countFiltered("Text",deleted=true,query="needle_%\\")==1)
            val imported = java.io.ByteArrayInputStream(byteArrayOf(1,2,3)).use { store.importSource(it,"shared.bin","application/octet-stream") }
            check(imported.kind=="File" && java.io.File(imported.path!!).readBytes().contentEquals(byteArrayOf(1,2,3)))
            store.purge(imported.id)
            result.putString("stream","PASS: sparse/dense/equal/no-op ranks, repair bound, clocks, groups, paging and literal full-history search\n"+report.joinToString("\n")+"\n")
            runner.finish(Activity.RESULT_OK,result)
        } catch(error: Throwable) {
            result.putString("stream","FAIL: ${error.stackTraceToString()}\n");runner.finish(Activity.RESULT_CANCELED,result)
        }
    }
}
