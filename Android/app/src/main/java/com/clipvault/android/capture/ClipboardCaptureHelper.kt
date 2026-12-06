package com.clipvault.android.capture

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import com.clipvault.android.data.ClipStore

/** Never logs clipboard contents. Does not grant access beyond Android's normal clipboard policy. */
internal object ClipboardCaptureHelper {
    enum class Result { SAVED, DUPLICATE, EMPTY, SENSITIVE, RESTRICTED }

    fun capture(context: Context, source: String): Result {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return try {
            val description = cm.primaryClipDescription ?: return note(context, source, Result.EMPTY)
            if (description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true ||
                description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) {
                return note(context, source, Result.SENSITIVE)
            }
            val clip = cm.primaryClip ?: return note(context, source, Result.RESTRICTED)
            if (clip.itemCount < 1) return note(context, source, Result.EMPTY)
            val item = clip.getItemAt(0)
            if (item.uri != null || item.intent != null) return note(context, source, Result.EMPTY)
            val text = item.text?.toString() ?: return note(context, source, Result.EMPTY)
            if (text.isBlank() || text.trimStart().startsWith("clipvault://", ignoreCase = true))
                return note(context, source, Result.EMPTY)
            val inserted = ClipStore.open(context).saveText(text)
            note(context, source, if (inserted) Result.SAVED else Result.DUPLICATE)
        } catch (_: SecurityException) {
            note(context, source, Result.RESTRICTED)
        } catch (_: Exception) {
            note(context, source, Result.RESTRICTED)
        }
    }

    fun saveSelectedText(context: Context, text: CharSequence?): Result {
        if (text.isNullOrBlank() || text.length > 200_000 ||
            text.startsWith("clipvault://", ignoreCase = true)) return note(context, "selection", Result.EMPTY)
        return try {
            val inserted = ClipStore.open(context).saveText(text.toString())
            note(context, "selection", if (inserted) Result.SAVED else Result.DUPLICATE)
        } catch (_: Exception) { note(context, "selection", Result.RESTRICTED) }
    }

    private fun note(ctx: Context, source: String, result: Result): Result {
        val prefs = ctx.applicationContext.getSharedPreferences("clipvault_capture_diagnostics", Context.MODE_PRIVATE)
        val editor = prefs.edit().putString("last_result", result.name)
            .putString("last_source", source)
            .putLong("last_result_at", System.currentTimeMillis())
            .putInt("attempts", prefs.getInt("attempts", 0) + 1)
        if (result == Result.SAVED) editor.putInt("saved", prefs.getInt("saved", 0) + 1)
        if (source == "balanced_direct" || source == "balanced_overlay") {
            editor.putInt("balanced_reads", prefs.getInt("balanced_reads", 0) + 1)
            if (result == Result.SAVED) editor.putInt("balanced_saved", prefs.getInt("balanced_saved", 0) + 1)
        }
        if (source == "clipboard_change_event" || source == "clipboard_event_overlay_focus") {
            editor.putInt("event_reads", prefs.getInt("event_reads", 0) + 1)
            if (result == Result.SAVED)
                editor.putInt("event_saved", prefs.getInt("event_saved", 0) + 1)
        }
        editor.apply()
        return result
    }
}
