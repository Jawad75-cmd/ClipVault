package com.clipvault.android.capture

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.clipvault.android.util.Preferences

/**
 * One-shot user-initiated clipboard capture. The focusable Activity is transparent,
 * 1x1 px and has no visible UI; it never launches MainActivity.
 * Android still needs to grant it window focus before clipboard access is attempted.
 */
class QuickCaptureActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())

    companion object {
        const val ACTION_QUICK_SETTINGS_SAVE = "com.clipvault.android.QUICK_SETTINGS_SAVE"
    }

    private var completed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        // Never use FLAG_NOT_FOCUSABLE: clipboard reads require this window to gain focus.
        window.setGravity(Gravity.TOP or Gravity.START)
        setContentView(View(this).apply { setBackgroundColor(Color.TRANSPARENT) })
        window.setLayout(1, 1)

        // Only a bounded fallback; normally focus arrives quickly and the Activity exits.
        main.postDelayed({
            if (!completed) {
                completed = true
                failureToast()
                finishWithoutAnimation()
            }
        }, 1500L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !completed) {
            // Give Quick Settings a moment to collapse before reading.
            main.postDelayed({ if (!completed && hasWindowFocus()) captureAndFinish() }, 90L)
        }
    }

    private fun captureAndFinish() {
        if (completed || !hasWindowFocus()) return
        completed = true
        val origin = if (intent?.action == ACTION_QUICK_SETTINGS_SAVE) "quick_settings" else "quick_action"
        val result = ClipboardCaptureHelper.capture(this, origin)
        // Silence the success case: a visible toast on every save is distracting.
        // Diagnostics remain available inside ClipVault; show feedback only for failure.
        when (result) {
            ClipboardCaptureHelper.Result.SAVED -> Unit
            ClipboardCaptureHelper.Result.DUPLICATE -> feedback("النص موجود مسبقًا في السجل", "Already exists in clipboard history")
            ClipboardCaptureHelper.Result.SENSITIVE -> feedback("لم يُحفظ محتوى حساس", "Sensitive content skipped")
            ClipboardCaptureHelper.Result.EMPTY -> feedback("ما فيه نص صالح للحفظ", "No text to save")
            ClipboardCaptureHelper.Result.RESTRICTED -> feedback("تعذّر قراءة الحافظة", "Clipboard access restricted")
        }
        finishWithoutAnimation()
    }

    private fun failureToast() = feedback("تعذّر بدء الحفظ السريع", "Quick Save could not get focus")

    private fun feedback(ar: String, en: String) {
        Toast.makeText(this, if (Preferences.language(this) == "ar") ar else en, Toast.LENGTH_SHORT).show()
    }

    private fun finishWithoutAnimation() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
