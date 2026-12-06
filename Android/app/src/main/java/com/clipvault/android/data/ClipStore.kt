package com.clipvault.android.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import com.clipvault.android.peer.PeerSyncManager
import com.clipvault.android.util.ClipVaultEvents

/** Only locally stored contents are read here; keyboard keystrokes are never passed to this class. */
data class Clip(
    val id: String,
    val kind: String,
    val content: String,
    val path: String?,
    val mime: String?,
    val createdAt: Long,
    val updatedAt: String,
    val pinned: Boolean,
    val deleted: Boolean,
    val sortOrder: Long,
    val owner: String?,
    val cloudAllowed: Boolean,
    val contentHash: String?
)


data class StorageStats(val textBytes: Long, val pictureBytes: Long, val fileBytes: Long, val databaseBytes: Long) {
    val total: Long get() = textBytes + pictureBytes + fileBytes + databaseBytes
}

class ClipStore private constructor(context: Context) : SQLiteOpenHelper(context.applicationContext, "clipvault-android.db", null, 5) {
    private val app = context.applicationContext
    /** 5 GiB limit for direct device sync only; no cloud binary uploads. */
    private val maxDirectBytes = 5L * 1024 * 1024 * 1024
    private fun changed() { ClipVaultEvents.changed("items"); PeerSyncManager.notifyLocalChange() }
    private val fileRoot: File get() = File(app.filesDir, "clips").apply { mkdirs() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE clips(
            id TEXT PRIMARY KEY, kind TEXT NOT NULL, content TEXT NOT NULL,
            file_path TEXT, mime TEXT, created_at INTEGER NOT NULL,
            updated_at TEXT NOT NULL, is_pinned INTEGER NOT NULL DEFAULT 0,
            is_deleted INTEGER NOT NULL DEFAULT 0, trashed_at INTEGER, sort_order INTEGER NOT NULL DEFAULT 0,
            cloud_owner TEXT, cloud_allowed INTEGER NOT NULL DEFAULT 0, content_hash TEXT,
            peer_received INTEGER NOT NULL DEFAULT 0
        )""")
        db.execSQL("CREATE INDEX clips_kind_deleted ON clips(kind,is_deleted,created_at)")
        db.execSQL("CREATE INDEX clips_owner ON clips(cloud_owner,cloud_allowed)")
        db.execSQL("""CREATE TABLE peer_tombstones(
            id TEXT PRIMARY KEY, kind TEXT NOT NULL, updated_at TEXT NOT NULL
        )""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS peer_tombstones(
                id TEXT PRIMARY KEY, kind TEXT NOT NULL, updated_at TEXT NOT NULL
            )""")
            db.execSQL("ALTER TABLE clips ADD COLUMN peer_received INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            // Previous Windows-sourced entries use small/negative ASC ranks; convert them
            // to Android's descending rank convention without touching local timestamps.
            db.execSQL("UPDATE clips SET sort_order=-sort_order WHERE sort_order<0")
        }
        if (oldVersion < 4) {
            db.execSQL("""INSERT OR IGNORE INTO peer_tombstones(id,kind,updated_at)
                SELECT id,'Text',updated_at FROM cloud_tombstones""")
            db.execSQL("DROP TABLE cloud_tombstones")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE clips ADD COLUMN trashed_at INTEGER")
            db.execSQL("""UPDATE clips SET trashed_at=COALESCE(
                CAST(strftime('%s', updated_at) AS INTEGER) * 1000, ?) WHERE is_deleted=1""",
                arrayOf(System.currentTimeMillis()))
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            db.execSQL("CREATE INDEX IF NOT EXISTS clips_page_order ON clips(is_deleted,is_pinned DESC,sort_order DESC,created_at DESC,id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS clips_category_order ON clips(kind,is_deleted,is_pinned DESC,sort_order DESC,created_at DESC,id)")
        }
    }

    private fun now(): String = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()
    private fun localMutationTime(where: String, args: Array<String>): String {
        val previous = readableDatabase.rawQuery("""SELECT updated_at FROM clips WHERE $where
            UNION ALL SELECT updated_at FROM peer_tombstones WHERE id IN (SELECT id FROM clips WHERE $where)""",
            args + args).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
        return LocalMutationTime.after(Instant.now(), previous)
    }
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02X".format(it) }

    private fun findTextDuplicate(text: String): List<String>? {
        val key = TextDuplicateKey.normalize(text)
        // Prefer a live equivalent over a trashed one if old duplicates exist.
        readableDatabase.rawQuery("SELECT id,is_deleted,content FROM clips WHERE kind='Text' ORDER BY is_deleted,created_at,id", null).use { rows ->
            while (rows.moveToNext()) {
                if (TextDuplicateKey.normalize(rows.getString(2)) == key)
                    return listOf(rows.getString(0), rows.getString(1))
            }
        }
        return null
    }

    @Synchronized fun saveText(text: String): Boolean {
        if (text.isBlank() || text.length > 200_000) return false
        val existing = findTextDuplicate(text)
        val updated = if (existing == null) now() else localMutationTime("id=?", arrayOf(existing[0]))
        if (existing != null) {
            // Space-equivalent capture is ignored; copying a trashed item still
            // restores that original row without replacing its saved formatting.
            if (existing[1] == "0") return false
            val values = ContentValues().apply {
                put("is_deleted", 0); putNull("trashed_at"); put("updated_at", updated)
            }
            writableDatabase.update("clips", values, "id=?", arrayOf(existing[0]))
            changed()
            return true
        }
        val id = UUID.randomUUID().toString()
        writableDatabase.insertOrThrow("clips", null, ContentValues().apply {
            put("id", id); put("kind", "Text"); put("content", text)
            put("created_at", System.currentTimeMillis()); put("updated_at", updated)
            put("sort_order", System.currentTimeMillis()); put("content_hash", hash(text))
        })
        changed()
        return true
    }

    /** Import from Android Share. Copies the URI into app-private storage: permission need not survive restart. */
    @Synchronized fun importUri(uri: Uri, mimeType: String?): Clip {
        val resolver = app.contentResolver
        var fileName = "Shared item"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) fileName = c.getString(0)
        }
        return resolver.openInputStream(uri)?.use { importSource(it, fileName, mimeType) }
            ?: throw IllegalArgumentException("Couldn't read shared file")
    }

    /** The caller owns the stream, so an Activity may finish after opening the URI. */
    @Synchronized fun importSource(input: java.io.InputStream, displayName: String, mimeType: String?): Clip {
        val fileName = displayName.take(180).ifBlank { "Shared item" }
        val kind = if (mimeType?.startsWith("image/") == true) "Image" else "File"
        val safeExt = fileName.substringAfterLast('.', "").take(8).filter { it.isLetterOrDigit() }
        val target = File(fileRoot, UUID.randomUUID().toString() + if (safeExt.isNotBlank()) ".$safeExt" else "")
        try {
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                var count = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    count += read.toLong()
                    if (count > maxDirectBytes) throw IllegalArgumentException("Maximum item size is 5 GB")
                    output.write(buffer, 0, read)
                }
            }
            val id = UUID.randomUUID().toString()
            val created = System.currentTimeMillis()
            val item = Clip(id, kind, fileName, target.absolutePath, mimeType, created,
                now(), false, false, created, null, false, null)
            insert(item)
            changed()
            return item
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    private fun insert(item: Clip) {
        writableDatabase.insertOrThrow("clips", null, ContentValues().apply {
            put("id", item.id); put("kind", item.kind); put("content", item.content)
            put("file_path", item.path); put("mime", item.mime)
            put("created_at", item.createdAt); put("updated_at", item.updatedAt)
            put("is_pinned", if (item.pinned) 1 else 0)
            put("is_deleted", if (item.deleted) 1 else 0)
            put("sort_order", item.sortOrder); put("cloud_owner", item.owner)
            put("cloud_allowed", if (item.cloudAllowed) 1 else 0)
            put("content_hash", item.contentHash)
        })
    }

    private fun filtered(kind: String, deleted: Boolean, query: String): Pair<String, Array<String>> {
        val clauses = mutableListOf("is_deleted=?")
        val args = mutableListOf(if (deleted) "1" else "0")
        when (kind) {
            "All" -> Unit
            "Files" -> clauses.add("kind IN ('File','Folder')")
            else -> { clauses.add("kind=?"); args.add(kind) }
        }
        if (query.isNotBlank()) {
            clauses.add("content LIKE ? ESCAPE '\\'")
            args.add("%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
        }
        return clauses.joinToString(" AND ") to args.toTypedArray()
    }

    @Synchronized fun list(kind: String, deleted: Boolean = false, search: String = "", limit: Int = 400, textPreview: Boolean = false): List<Clip> =
        listPage(kind, deleted, search, 0, limit, textPreview)

    /** Search runs against full stored content; only the requested rows/previews cross the cursor. */
    @Synchronized fun listPage(kind: String, deleted: Boolean = false, query: String = "", offset: Int = 0,
                              limit: Int = 100, textPreview: Boolean = true): List<Clip> {
        require(offset >= 0 && limit >= 0)
        if (limit == 0) return emptyList()
        val (where, args) = filtered(kind, deleted, query)
        val content = if (textPreview) "CASE WHEN kind='Text' THEN substr(content,1,351) ELSE content END" else "content"
        return readableDatabase.rawQuery("""SELECT id,kind,$content AS content,file_path,mime,created_at,updated_at,
            is_pinned,is_deleted,sort_order,cloud_owner,cloud_allowed,content_hash FROM clips WHERE $where
            ORDER BY is_pinned DESC,sort_order DESC,created_at DESC,id ASC LIMIT ? OFFSET ?""",
            args + arrayOf(limit.toString(), offset.toString())).use { c ->
            buildList { while (c.moveToNext()) add(Clip(
                c.getString(0),c.getString(1),c.getString(2),c.stringOrNull("file_path"),c.stringOrNull("mime"),
                c.getLong(5),c.getString(6),c.getInt(7)==1,c.getInt(8)==1,c.getLong(9),
                c.stringOrNull("cloud_owner"),c.getInt(11)==1,c.stringOrNull("content_hash"))) }
        }
    }

    @Synchronized fun countFiltered(kind: String, deleted: Boolean = false, query: String = ""): Int {
        val (where, args) = filtered(kind, deleted, query)
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM clips WHERE $where", args).use { it.moveToFirst(); it.getInt(0) }
    }
    private fun android.database.Cursor.stringOrNull(column: String): String? {
        val idx = getColumnIndexOrThrow(column)
        return if (isNull(idx)) null else getString(idx)
    }

    @Synchronized fun count(kind: String, deleted: Boolean = false): Int {
        val where = when (kind) {
            "All" -> "is_deleted=?"
            "Files" -> "is_deleted=? AND kind IN ('File','Folder')"
            else -> "is_deleted=? AND kind=?"
        }
        val args = if (kind == "All" || kind == "Files") arrayOf(if (deleted) "1" else "0") else
            arrayOf(if (deleted) "1" else "0", kind)
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM clips WHERE $where", args).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized fun get(id: String): Clip? = readableDatabase.rawQuery("SELECT * FROM clips WHERE id=?", arrayOf(id)).use { cursor ->
        if (!cursor.moveToFirst()) null else Clip(
            cursor.getString(cursor.getColumnIndexOrThrow("id")), cursor.getString(cursor.getColumnIndexOrThrow("kind")),
            cursor.getString(cursor.getColumnIndexOrThrow("content")), cursor.stringOrNull("file_path"), cursor.stringOrNull("mime"),
            cursor.getLong(cursor.getColumnIndexOrThrow("created_at")), cursor.getString(cursor.getColumnIndexOrThrow("updated_at")),
            cursor.getInt(cursor.getColumnIndexOrThrow("is_pinned")) == 1,
            cursor.getInt(cursor.getColumnIndexOrThrow("is_deleted")) == 1,
            cursor.getLong(cursor.getColumnIndexOrThrow("sort_order")), cursor.stringOrNull("cloud_owner"),
            cursor.getInt(cursor.getColumnIndexOrThrow("cloud_allowed")) == 1, cursor.stringOrNull("content_hash")
        )
    }

    @Synchronized fun togglePin(id: String) {
        val statement = writableDatabase.compileStatement("UPDATE clips SET is_pinned=1-is_pinned, updated_at=? WHERE id=?")
        statement.use {
            it.bindString(1, localMutationTime("id=?", arrayOf(id)))
            it.bindString(2, id)
            if (it.executeUpdateDelete() > 0) changed()
        }
    }
    private data class RankRow(val id: String, val kind: String, val pinned: Boolean, val deleted: Boolean,
                               val rank: Long, val created: Long)
    private fun rankRow(id: String): RankRow? = readableDatabase.rawQuery(
        "SELECT id,kind,is_pinned,is_deleted,sort_order,created_at FROM clips WHERE id=?", arrayOf(id)).use { c ->
        if (!c.moveToFirst()) null else RankRow(c.getString(0),c.getString(1),c.getInt(2)==1,c.getInt(3)==1,c.getLong(4),c.getLong(5))
    }
    private fun category(kind: String) = if (kind == "Text" || kind == "Image") kind else "Files"
    private fun rankGroup(row: RankRow): Pair<String, Array<String>> {
        val (where, args) = filtered(category(row.kind), false, "")
        return "$where AND is_pinned=?" to (args + if (row.pinned) "1" else "0")
    }
    private fun rankPosition(row: RankRow): Int {
        val (where,args) = rankGroup(row)
        return readableDatabase.rawQuery("""SELECT COUNT(*) FROM clips WHERE $where AND
            (sort_order>? OR (sort_order=? AND created_at>?) OR (sort_order=? AND created_at=? AND id<?))""",
            args + arrayOf(row.rank.toString(),row.rank.toString(),row.created.toString(),row.rank.toString(),row.created.toString(),row.id))
            .use { it.moveToFirst(); it.getInt(0) }
    }
    private fun rankPage(row: RankRow, offset: Int, limit: Int, excludeSource: Boolean = true): List<RankRow> {
        val (where,args) = rankGroup(row)
        return readableDatabase.rawQuery("""SELECT id,kind,is_pinned,is_deleted,sort_order,created_at FROM clips
            WHERE $where ${if (excludeSource) "AND id<>?" else ""}
            ORDER BY sort_order DESC,created_at DESC,id ASC LIMIT ? OFFSET ?""",
            args + (if (excludeSource) arrayOf(row.id) else emptyArray()) + arrayOf(limit.toString(),offset.toString()))
            .use { c -> buildList { while(c.moveToNext()) add(RankRow(c.getString(0),c.getString(1),c.getInt(2)==1,c.getInt(3)==1,c.getLong(4),c.getLong(5))) } }
    }

    @Synchronized fun moveItem(id: String, up: Boolean): Boolean {
        val row = rankRow(id) ?: return false
        if (row.deleted) return false
        val position = rankPosition(row)
        val destination = position + if (up) -1 else 1
        if (destination < 0) return false
        val target = rankPage(row, destination, 1, false).firstOrNull() ?: return false
        return reorderItem(id, target.id)
    }

    /** Must be called on the ordered background worker; never reads clip contents. */
    @Synchronized fun reorderItem(sourceId: String, targetId: String): Boolean =
        reorderItemChangedRows(sourceId, targetId) > 0

    /** Changed-row count is also useful for verifying sparse updates without observing global SQLite counters. */
    @Synchronized fun reorderItemChangedRows(sourceId: String, targetId: String): Int {
        if (sourceId == targetId) return 0
        val db = writableDatabase
        var changedRows = 0
        db.beginTransaction()
        try {
            val source = rankRow(sourceId) ?: return 0
            val target = rankRow(targetId) ?: return 0
            if (source.deleted || target.deleted || source.pinned != target.pinned || category(source.kind) != category(target.kind)) return 0
            val from = rankPosition(source)
            val insertion = rankPosition(target)
            if (from == insertion) return 0
            var updates: List<Pair<String,Long>>? = null
            // At most 127 neighbors plus the moving row; pathological larger equal-rank runs fail
            // atomically rather than pause the UI worker to rewrite an entire history.
            for (radius in listOf(0,1,2,4,8,16,32,63)) {
                val start = (insertion-radius).coerceAtLeast(0)
                val window = rankPage(source,start,2*radius).toMutableList()
                val at = insertion-start
                if (at > window.size) continue
                window.add(at,source)
                val higher = if (start == 0) null else rankPage(source,start-1,1).firstOrNull()?.rank
                val lower = rankPage(source,start+window.size-1,1).firstOrNull()?.rank
                val ranks = SortRanks.between(higher,lower,window.size) ?: continue
                updates = window.zip(ranks).filter { (row,rank) -> row.rank != rank }.map { (row,rank) -> row.id to rank }
                break
            }
            val planned = updates ?: return 0
            if (planned.isEmpty()) return 0
            val ids = planned.map { it.first }.toTypedArray()
            val changedAt = localMutationTime("id IN (${ids.joinToString(",") { "?" }})", ids)
            db.compileStatement("UPDATE clips SET sort_order=?,updated_at=? WHERE id=? AND sort_order<>?").use { statement ->
                for ((id,rank) in planned) {
                    statement.bindLong(1,rank); statement.bindString(2,changedAt); statement.bindString(3,id); statement.bindLong(4,rank)
                    changedRows += statement.executeUpdateDelete()
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (changedRows > 0) changed()
        return changedRows
    }
    @Synchronized fun setDeleted(id: String, deleted: Boolean) {
        val value = if (deleted) 1 else 0
        val count = writableDatabase.update("clips", ContentValues().apply {
            put("is_deleted", value); put("updated_at", localMutationTime("id=?", arrayOf(id)))
            if (deleted) put("trashed_at", System.currentTimeMillis()) else putNull("trashed_at")
        }, "id=? AND is_deleted<>?", arrayOf(id, value.toString()))
        if (count > 0) changed()
    }
    @Synchronized fun purge(id: String) {
        val item = get(id) ?: return
        val time = localMutationTime("id=?", arrayOf(id))
        writableDatabase.beginTransaction()
        try {
            writableDatabase.insertWithOnConflict("peer_tombstones", null, ContentValues().apply {
                put("id", item.id); put("kind", item.kind); put("updated_at", time)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            writableDatabase.delete("clips", "id=?", arrayOf(id))
            writableDatabase.setTransactionSuccessful()
        } finally { writableDatabase.endTransaction() }
        if (item.path != null) File(item.path).takeIf { it.canonicalPath.startsWith(fileRoot.canonicalPath + File.separator) }?.deleteRecursively()
        changed()
    }
    @Synchronized fun restoreAllTrash() {
        val updated = writableDatabase.update("clips", ContentValues().apply {
            put("is_deleted", 0)
            putNull("trashed_at")
            put("updated_at", localMutationTime("is_deleted=1", emptyArray()))
        }, "is_deleted=1", null)
        if (updated > 0) changed()
    }

    @Synchronized fun trashAll(kind: String) {
        val filter = if (kind == "Files") "kind IN ('File','Folder')" else "kind=?"
        val args = if (kind == "Files") emptyArray() else arrayOf(kind)
        val updated = writableDatabase.update("clips", ContentValues().apply {
            put("is_deleted", 1); put("updated_at", localMutationTime("is_deleted=0 AND $filter", args)); put("trashed_at", System.currentTimeMillis())
        }, "is_deleted=0 AND $filter", args)
        if (updated > 0) changed()
    }

    @Synchronized fun clearTrash() = purgeMatching("is_deleted=1", emptyArray())

    @Synchronized fun purgeExpiredTrash() = purgeMatching("is_deleted=1 AND trashed_at<=?",
        arrayOf((System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(30)).toString()))

    @Synchronized fun eraseAllContent(): Int {
        val removed = purgeMatching("1=1", emptyArray())
        fileRoot.listFiles()?.forEach { path ->
            runCatching { if (path.canonicalPath.startsWith(fileRoot.canonicalPath + File.separator)) path.deleteRecursively() }
        }
        return removed
    }

    private fun purgeMatching(where: String, args: Array<String>): Int {
        val db = writableDatabase
        val paths = mutableListOf<String>()
        var removed = 0
        db.beginTransaction()
        try {
            db.rawQuery("SELECT file_path FROM clips WHERE ($where) AND file_path IS NOT NULL", args).use {
                while (it.moveToNext()) paths.add(it.getString(0))
            }
            db.execSQL("""INSERT OR REPLACE INTO peer_tombstones(id,kind,updated_at)
                SELECT id,kind,? FROM clips WHERE $where""", arrayOf(localMutationTime(where, args), *args))
            removed = db.delete("clips", where, args)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val root = fileRoot.canonicalPath + File.separator
        paths.forEach { path ->
            runCatching { File(path).takeIf { it.canonicalPath.startsWith(root) }?.deleteRecursively() }
        }
        if (removed > 0) changed()
        return removed
    }

    private fun safeInstant(text: String): Instant = try { Instant.parse(text) } catch (_: Exception) { Instant.EPOCH }
    fun stats(): StorageStats {
        val text = readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(length(CAST(content AS BLOB))),0) FROM clips WHERE kind='Text'", null
        ).use { it.moveToFirst(); it.getLong(0) }
        val paths = readableDatabase.rawQuery("SELECT kind,file_path FROM clips WHERE file_path IS NOT NULL", null)
            .use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) } }
        var images = 0L
        var files = 0L
        for ((kind, path) in paths) {
            val file = File(path)
            when (kind) {
                "Image" -> images += file.length()
                "File" -> files += file.length()
                "Folder" -> files += file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }
        }
        val dbFile = app.getDatabasePath("clipvault-android.db")
        val db = dbFile.length() + File(dbFile.path + "-wal").length() + File(dbFile.path + "-shm").length()
        // DB pages already contain text records: subtract their estimated text payload to avoid counting it twice.
        return StorageStats(text, images, files, (db - text).coerceAtLeast(0))
    }

    /** Peer snapshots include locally saved data only; records from another Supabase account are not shared. */
    @Synchronized fun peerSnapshot(allowsKind: (String) -> Boolean): List<PeerClip> {
        val live = list("All", limit = 100_000).plus(list("All", deleted = true, limit = 100_000))
            .asSequence().filter { allowsKind(it.kind) }
            .filter { it.owner == null }
            .map { clip ->
                PeerClip(clip.id, clip.kind, clip.content, clip.pinned, clip.deleted, false,
                    -clip.sortOrder, clip.contentHash ?: if (clip.kind == "Text") hash(clip.content) else null,
                    clip.updatedAt, clip.path)
            }.toMutableList()
        readableDatabase.rawQuery("SELECT id,kind,updated_at FROM peer_tombstones", null).use { c ->
            while (c.moveToNext()) {
                val kind = c.getString(1)
                if (allowsKind(kind)) live.add(PeerClip(c.getString(0), kind,
                    "", false, true, true, 0, null, c.getString(2), null))
            }
        }
        return live.distinctBy { it.id }
    }

    /** Import of peer-owned text NEVER opts it into the recipient's cloud account. */
    @Synchronized fun applyPeer(item: PeerClip, staged: File?, acceptText: Boolean,
        semanticChange: ((Boolean) -> Unit)? = null,
        commitReceive: (((() -> Boolean)) -> Boolean)? = null): Boolean {
        try { UUID.fromString(item.id) } catch (_: Exception) { return false }
        if (item.kind !in setOf("Text", "Image", "File", "Folder") ||
            (item.kind == "Text" && !acceptText) || item.content.length > 1_000_000) return false
        if (item.kind == "Text" && !item.purged && item.contentHash != null &&
            !hash(item.content).equals(item.contentHash, ignoreCase = true)) return false
        val time = safeInstant(item.updatedAt)
        if (time == Instant.EPOCH) return false
        val tombstoneTime = readableDatabase.rawQuery("SELECT updated_at FROM peer_tombstones WHERE id=?", arrayOf(item.id)).use { c ->
            if (c.moveToFirst()) safeInstant(c.getString(0)) else null
        }
        if (tombstoneTime != null && !time.isAfter(tombstoneTime)) return false
        val current = get(item.id)
        val unchangedState = current != null && current.kind == item.kind && current.content == item.content &&
            current.pinned == item.pinned && current.deleted == item.deleted && -current.sortOrder == item.sortOrder &&
            current.contentHash.equals(item.contentHash, ignoreCase = true) &&
            (item.kind == "Text" || item.deleted || current.path?.let { File(it).exists() } == true)
        val missingFile = item.kind != "Text" && current != null && !current.deleted && !item.deleted &&
            (current.path == null || !File(current.path).exists()) && staged != null
        if (current != null && !time.isAfter(safeInstant(current.updatedAt)) &&
            !(missingFile && !time.isBefore(safeInstant(current.updatedAt)))) return false
        if (item.purged) {
            val oldPath = current?.path
            writableDatabase.beginTransaction()
            try {
                writableDatabase.delete("clips", "id=?", arrayOf(item.id))
                writableDatabase.insertWithOnConflict("peer_tombstones", null, ContentValues().apply {
                    put("id", item.id); put("kind", item.kind); put("updated_at", item.updatedAt)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                writableDatabase.setTransactionSuccessful()
            } finally { writableDatabase.endTransaction() }
            if (oldPath != null) File(oldPath).takeIf { it.canonicalPath.startsWith(fileRoot.canonicalPath + File.separator) }?.deleteRecursively()
            return true
        }
        if (item.kind == "Text" && current == null) {
            if (findTextDuplicate(item.content) != null) return false
        }
        var savedPath = current?.path
        var replacement: File? = null
        if (item.kind != "Text" && !item.deleted && staged == null) {
            val file = savedPath?.let(::File) ?: return false
            if (current?.kind != item.kind || current.content != item.content ||
                !current.contentHash.equals(item.contentHash, ignoreCase = true) ||
                !(if (item.kind == "Folder") file.isDirectory else file.isFile)) return false
        } else if (item.kind != "Text" && !item.deleted) {
            if (staged == null || !staged.isFile || staged.length() > maxDirectBytes) return false
            val safeName = UUID.randomUUID().toString() + if (item.kind == "Folder") "" else when (item.kind) {
                "Image" -> when {
                    item.content.endsWith(".jpg", true) || item.content.endsWith(".jpeg", true) -> ".jpg"
                    item.content.endsWith(".webp", true) -> ".webp"
                    else -> ".png"
                }
                else -> "." + item.content.substringAfterLast('.', "bin").filter { it.isLetterOrDigit() }.take(8).ifBlank { "bin" }
            }
            val target = File(fileRoot, safeName)
            try {
                if (item.kind == "Folder") unpackPeerFolder(staged, target)
                else staged.copyTo(target, overwrite = false)
                replacement = target
                savedPath = target.absolutePath
            } catch (e: Exception) {
                target.deleteRecursively(); throw e
            }
        }
        val values = ContentValues().apply {
            put("id", item.id); put("kind", item.kind); put("content", item.content)
            put("file_path", savedPath); put("mime", if (item.kind == "Image") "image/*" else "application/octet-stream")
            put("created_at", maxOf(current?.createdAt ?: 0L, time.toEpochMilli().coerceAtLeast(0L)))
            put("updated_at", item.updatedAt); put("is_pinned", if (item.pinned) 1 else 0)
            put("is_deleted", if (item.deleted) 1 else 0); put("sort_order", -item.sortOrder)
            if (!item.deleted) putNull("trashed_at")
            else if (current?.deleted != true) put("trashed_at", minOf(time.toEpochMilli(), System.currentTimeMillis()))
            put("cloud_owner", current?.owner) // Preserve original owner on updates, never adopt peer data.
            put("cloud_allowed", if (current?.cloudAllowed == true) 1 else 0)
            put("content_hash", item.contentHash)
            put("peer_received", if (current?.owner == null) 1 else 0)
        }
        try {
            val commitPrepared = {
            val db = writableDatabase
            db.beginTransaction()
            try {
                if (current == null) db.insertOrThrow("clips", null, values)
                else check(db.update("clips", values, "id=?", arrayOf(item.id)) == 1)
                if (tombstoneTime != null) db.delete("peer_tombstones", "id=?", arrayOf(item.id))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            true
            }
            if (!(commitReceive?.invoke(commitPrepared) ?: commitPrepared())) {
                replacement?.deleteRecursively()
                return false
            }
        } catch (e: Exception) {
            replacement?.deleteRecursively()
            throw e
        }
        semanticChange?.invoke(!unchangedState)
        if (replacement != null) current?.path?.let { old ->
            File(old).takeIf { it.canonicalPath.startsWith(fileRoot.canonicalPath + File.separator) }?.deleteRecursively()
        }
        return true
    }

    private fun unpackPeerFolder(zip: File, target: File) {
        if (!target.mkdirs()) throw java.io.IOException("Cannot create destination folder")
        var total = 0L
        java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                val destination = File(target, entry.name)
                if (!destination.canonicalPath.startsWith(target.canonicalPath + File.separator))
                    throw java.io.IOException("Unsafe folder archive")
                if (entry.isDirectory) destination.mkdirs() else {
                    destination.parentFile?.mkdirs()
                    destination.outputStream().use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > maxDirectBytes) throw java.io.IOException("Folder exceeds 5 GB")
                            output.write(buffer, 0, count)
                        }
                    }
                }
                input.closeEntry()
            }
        }
    }

    companion object {
        @Volatile private var instance: ClipStore? = null
        fun open(context: Context): ClipStore = instance ?: synchronized(this) {
            instance ?: ClipStore(context).also { instance = it }
        }
    }
}

/** Windows `clipvault_items` fields; content IDs and deletion flags survive both platforms. */

/** Windows PeerSyncService wire representation, GUID keys and ISO UTC dates. */
data class PeerClip(
    val id: String, val kind: String, val content: String, val pinned: Boolean,
    val deleted: Boolean, val purged: Boolean, val sortOrder: Long,
    val contentHash: String?, val updatedAt: String, val path: String?
) {
    val hasPayload: Boolean get() = path?.let { if (kind == "Folder") File(it).isDirectory else File(it).isFile } == true
}
