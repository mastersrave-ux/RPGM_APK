package com.ujang.rpgmkotlin

import android.content.Context

/**
 * State bersama antara layar utama dan foreground service.
 * Nilainya disimpan agar permintaan berhenti tidak hilang saat Activity dibuat ulang.
 */
internal class TranslationRuntimeState(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isRunning: Boolean
        get() = prefs.getBoolean(KEY_RUNNING, false)
        set(value) { prefs.edit().putBoolean(KEY_RUNNING, value).apply() }

    var stopRequested: Boolean
        get() = prefs.getBoolean(KEY_STOP_REQUESTED, false)
        set(value) { prefs.edit().putBoolean(KEY_STOP_REQUESTED, value).apply() }

    companion object {
        const val PREFS_NAME = "translation_runtime"
        const val KEY_RUNNING = "is_running"
        const val KEY_STOP_REQUESTED = "stop_requested"
    }
}
