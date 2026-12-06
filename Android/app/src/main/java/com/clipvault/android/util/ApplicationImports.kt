package com.clipvault.android.util

import android.content.Context
import com.clipvault.android.data.ClipStore
import org.json.JSONObject
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors

/** Owns opened sources and disk work, never an Activity or its executors. */
object ApplicationImports {
    data class Source(val input: InputStream, val name: String, val mime: String?)
    data class Result(val id: String, val saved: Int, val total: Int, val screen: String, val error: String?)
    private val worker = Executors.newSingleThreadExecutor()
    fun submit(context: Context, sources: List<Source>, text: String?, errors: List<String> = emptyList()): String {
        val app = context.applicationContext
        val id = UUID.randomUUID().toString()
        worker.execute {
            val failures = errors.toMutableList()
            var saved = 0
            try {
                val store = ClipStore.open(app)
                if (sources.isEmpty() && !text.isNullOrBlank()) {
                    try { if (store.saveText(text)) saved++ } catch (error: Exception) { failures.add(error.message ?: "Import failed") }
                }
                for (source in sources) {
                    try { source.input.use { store.importSource(it, source.name, source.mime) }; saved++ }
                    catch (error: Exception) { failures.add(error.message ?: "Import failed") }
                }
            } catch (error: Exception) {
                failures.add(error.message ?: "Import failed")
            } finally {
                sources.forEach { runCatching { it.input.close() } }
                val target = if (sources.isEmpty() && !text.isNullOrBlank()) "Text" else if (sources.any { it.mime?.startsWith("image/") == true }) "Pictures" else "Files"
                val total = sources.size + errors.size + if (sources.isEmpty() && !text.isNullOrBlank()) 1 else 0
                val json = JSONObject().put("id", id).put("saved", saved).put("total", total).put("screen", target)
                    .put("error", failures.firstOrNull())
                app.getSharedPreferences("clipvault_import_results", 0).edit().putString("job:$id", json.toString()).commit()
                ClipVaultEvents.changed("share_import")
            }
        }
        return id
    }
    @Synchronized fun consume(context: Context, preferredId: String?): Result? {
        val prefs = context.applicationContext.getSharedPreferences("clipvault_import_results", 0)
        val key = preferredId?.let { "job:$it" }?.takeIf { prefs.contains(it) }
            ?: prefs.all.keys.firstOrNull { it.startsWith("job:") } ?: return null
        val raw = prefs.getString(key, null) ?: return null
        val value = JSONObject(raw)
        if (!prefs.edit().remove(key).commit()) return null
        return Result(value.getString("id"), value.getInt("saved"), value.getInt("total"), value.getString("screen"), value.optString("error").takeUnless { it == "null" || it.isBlank() })
    }
}
