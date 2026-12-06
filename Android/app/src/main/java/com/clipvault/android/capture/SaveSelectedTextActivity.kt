package com.clipvault.android.capture

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.clipvault.android.util.Preferences

/** Handles Android's explicit 'Process text' menu action: no clipboard read permission needed. */
class SaveSelectedTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            val input = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            val result = ClipboardCaptureHelper.saveSelectedText(this, input)
            val ar = Preferences.language(this) == "ar"
            val message = when (result) {
                ClipboardCaptureHelper.Result.SAVED -> if (ar) "تم الحفظ" else "Saved to ClipVault"
                ClipboardCaptureHelper.Result.DUPLICATE -> if (ar) "محفوظ مسبقًا" else "Already saved"
                else -> if (ar) "تعذر حفظ النص" else "Unable to save text"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
