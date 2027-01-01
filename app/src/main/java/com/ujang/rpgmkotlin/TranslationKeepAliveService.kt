package com.ujang.rpgmkotlin

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

class TranslationKeepAliveService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "RPGM Translate berjalan", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Menjaga proses terjemahan tetap berjalan saat layar mati"
                    setShowBadge(false)
                }
            )
        }
        val stopIntent = Intent(this, TranslationKeepAliveService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("RPGM Translate sedang berjalan")
            .setContentText("Terjemahan berjalan. Hasil disimpan berkala melalui checkpoint.")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_media_pause, "Berhenti", stopPendingIntent)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RPGMSuite:TranslationCpu").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Tunggu batch aktif selesai agar checkpoint tetap tersimpan.
                TranslationRuntimeState(applicationContext).stopRequested = true
                updateNotification("Permintaan berhenti diterima. Menunggu batch aktif selesai...")
            }
            ACTION_UPDATE_PROGRESS -> {
                val current = intent.getIntExtra(EXTRA_CURRENT, 0).coerceAtLeast(0)
                val total = intent.getIntExtra(EXTRA_TOTAL, 0).coerceAtLeast(0)
                val label = intent.getStringExtra(EXTRA_LABEL).orEmpty().take(120)
                val detail = if (total > 0) "$label • $current/$total" else label.ifBlank { "Terjemahan sedang berjalan..." }
                updateNotification(detail, current, total)
            }
        }
        return START_NOT_STICKY
    }

    private fun updateNotification(text: String, current: Int? = null, total: Int? = null) {
        // Aksi berhenti harus tetap tersedia setelah notifikasi progres diperbarui.
        val stopIntent = Intent(this, TranslationKeepAliveService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("RPGM Translate sedang berjalan")
            .setContentText(text)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_media_pause, "Berhenti", stopPendingIntent)
        if (current != null && total != null && total > 0) {
            builder.setProgress(total, current.coerceAtMost(total), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, builder.build())
    }

    override fun onDestroy() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "rpgm_translation_running"
        private const val NOTIFICATION_ID = 2901
        private const val REQUEST_STOP = 2902
        private const val ACTION_STOP = "com.ujang.rpgmkotlin.action.STOP_TRANSLATION"
        const val ACTION_UPDATE_PROGRESS = "com.ujang.rpgmkotlin.action.UPDATE_PROGRESS"
        const val EXTRA_CURRENT = "progress_current"
        const val EXTRA_TOTAL = "progress_total"
        const val EXTRA_LABEL = "progress_label"
    }
}
