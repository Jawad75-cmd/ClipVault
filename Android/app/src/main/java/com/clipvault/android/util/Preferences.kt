package com.clipvault.android.util

import android.content.Context

object Preferences {
    private const val FILE = "clipvault_preferences"
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    fun peerEnabled(ctx: Context) = prefs(ctx).getBoolean("peer_enabled", false)
    fun setPeerEnabled(ctx: Context, enabled: Boolean) = prefs(ctx).edit().putBoolean("peer_enabled", enabled).apply()
    fun language(ctx: Context) = prefs(ctx).getString("language", "en") ?: "en"
    fun setLanguage(ctx: Context, language: String) = prefs(ctx).edit().putString("language", language).apply()
    fun theme(ctx: Context) = prefs(ctx).getString("theme", "purple") ?: "purple"
    fun setTheme(ctx: Context, theme: String) = prefs(ctx).edit().putString("theme", theme).apply()
}
