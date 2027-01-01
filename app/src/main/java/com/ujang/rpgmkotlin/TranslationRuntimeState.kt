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

    /** Snapshot progres terakhir untuk pemulihan UI/worker setelah Activity dibuat ulang. */
    var progressCurrent: Int
        get() = prefs.getInt(KEY_PROGRESS_CURRENT, 0)
        set(value) { prefs.edit().putInt(KEY_PROGRESS_CURRENT, value.coerceAtLeast(0)).apply() }

    var progressTotal: Int
        get() = prefs.getInt(KEY_PROGRESS_TOTAL, 0)
        set(value) { prefs.edit().putInt(KEY_PROGRESS_TOTAL, value.coerceAtLeast(0)).apply() }

    var progressLabel: String
        get() = prefs.getString(KEY_PROGRESS_LABEL, "Siap") ?: "Siap"
        set(value) { prefs.edit().putString(KEY_PROGRESS_LABEL, value.take(240)).apply() }

    fun updateProgress(current: Int, total: Int, label: String = "") {
        prefs.edit()
            .putInt(KEY_PROGRESS_CURRENT, current.coerceAtLeast(0))
            .putInt(KEY_PROGRESS_TOTAL, total.coerceAtLeast(0))
            .putString(KEY_PROGRESS_LABEL, label.take(240).ifBlank { "$current / $total" })
            .apply()
    }

    companion object {
        const val PREFS_NAME = "translation_runtime"
        const val KEY_RUNNING = "is_running"
        const val KEY_STOP_REQUESTED = "stop_requested"
        private const val KEY_PROGRESS_CURRENT = "progress_current"
        private const val KEY_PROGRESS_TOTAL = "progress_total"
        private const val KEY_PROGRESS_LABEL = "progress_label"
    }
}
