package com.clipvault.android.ui

import android.annotation.TargetApi
import android.app.Activity
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/** Kept separate so Android 8-12 never need to resolve Android 13 callback types. */
@TargetApi(33)
internal object BackGestureCompat {
    fun register(activity:Activity,onBack:()->Unit):Any {
        val callback=OnBackInvokedCallback {onBack()}
        activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,callback)
        return callback
    }
    fun unregister(activity:Activity,token:Any) {
        activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(token as OnBackInvokedCallback)
    }
}
