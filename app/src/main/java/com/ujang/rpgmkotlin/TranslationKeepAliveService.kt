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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.FileOutputStream

class TranslationKeepAliveService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var translationJob: Job? = null
    private val runtimeState by lazy { TranslationRuntimeState(applicationContext) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeTaskLabel: String = "JSON"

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
            ACTION_START_JSON -> startJsonTranslation()
            ACTION_START_CSV -> startCsvTranslation()
            ACTION_STOP -> {
                // Tunggu batch aktif selesai agar checkpoint tetap tersimpan.
                TranslationRuntimeState(applicationContext).stopRequested = true
                updateNotification("Permintaan berhenti diterima. Menunggu batch aktif selesai...")
                publishEvent(EXTRA_LOG to "[SERVICE] Permintaan berhenti diterima.")
            }
            ACTION_UPDATE_PROGRESS -> {
                val current = intent.getIntExtra(EXTRA_CURRENT, 0).coerceAtLeast(0)
                val total = intent.getIntExtra(EXTRA_TOTAL, 0).coerceAtLeast(0)
                val label = intent.getStringExtra(EXTRA_LABEL).orEmpty().take(120)
                val detail = if (total > 0) "$label • $current/$total" else label.ifBlank { "Terjemahan sedang berjalan..." }
                runtimeState.updateProgress(current, total, label)
                updateNotification(detail, current, total)
                publishEvent(EXTRA_CURRENT to current, EXTRA_TOTAL to total, EXTRA_LABEL to label)
            }
        }
        return START_NOT_STICKY
    }

    private fun startJsonTranslation() {
        if (translationJob?.isActive == true) {
            updateNotification("Penerjemahan JSON masih berjalan.")
            return
        }
        runtimeState.stopRequested = false
        runtimeState.isRunning = true
        activeTaskLabel = "JSON"
        runtimeState.lastError = ""
        runtimeState.lastTask = activeTaskLabel
        runtimeState.lastStatus = "running"
        publishEvent(EXTRA_LOG to "[SERVICE] Worker JSON diambil alih oleh foreground service.")
        translationJob = serviceScope.launch {
            var outcome = "completed"
            var errorDetail = ""
            try {
                val worker = TranslationRuntimeFactory(applicationContext).createJsonWorker(
                    onLog = { message ->
                        appendDiagnostic(message)
                        publishEvent(EXTRA_LOG to message)
                    },
                    onProgress = { current, total, label ->
                        runtimeState.updateProgress(current, total, label)
                        updateNotification(label, current, total)
                        publishEvent(EXTRA_CURRENT to current, EXTRA_TOTAL to total, EXTRA_LABEL to label)
                    },
                    onComplete = {
                        publishEvent(EXTRA_COMPLETE to true)
                    }
                )
                worker.run()
            } catch (e: CancellationException) {
                outcome = if (runtimeState.stopRequested) "stopped" else "interrupted"
                throw e
            } catch (e: Exception) {
                outcome = "error"
                val detail = e.message ?: e.javaClass.simpleName
                appendDiagnostic("[ERROR] $detail")
                appendDiagnostic("[ERROR] Tipe exception: ${e.javaClass.name}")
                appendDiagnostic("[ERROR] Stack trace: ${e.stackTraceToString()}")
                errorDetail = detail
                runtimeState.lastError = detail
                publishEvent(EXTRA_LOG to "[ERROR] $detail", EXTRA_ERROR to detail)
                updateNotification("Terjemahan gagal: $detail")
            } finally {
                runtimeState.isRunning = false
                // Error harus tetap menjadi status utama walaupun permintaan berhenti
                // sudah diterima sebelum exception terjadi.
                val stopped = outcome == "stopped" || (outcome == "completed" && runtimeState.stopRequested)
                val finalStatus = when {
                    outcome == "error" -> "error"
                    outcome == "interrupted" -> "interrupted"
                    stopped -> "stopped"
                    else -> "completed"
                }
                runtimeState.recordTerminal(finalStatus, activeTaskLabel, errorDetail)
                publishEvent(EXTRA_FINISHED to true, EXTRA_STOPPED to stopped, EXTRA_ERROR to errorDetail)
                when (finalStatus) {
                    "stopped" -> updateNotification("Dihentikan. Checkpoint tersimpan.")
                    "error" -> updateNotification("Terjemahan gagal: $errorDetail")
                    "interrupted" -> updateNotification("Proses terputus. Lanjutkan dari checkpoint.")
                    else -> updateNotification("Proses $activeTaskLabel selesai.")
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startCsvTranslation() {
        if (translationJob?.isActive == true) {
            updateNotification("Penerjemahan ${activeTaskLabel} masih berjalan.")
            return
        }
        runtimeState.stopRequested = false
        runtimeState.isRunning = true
        activeTaskLabel = "CSV"
        runtimeState.lastError = ""
        runtimeState.lastTask = activeTaskLabel
        runtimeState.lastStatus = "running"
        publishEvent(EXTRA_LOG to "[SERVICE] Worker CSV diambil alih oleh foreground service.")
        translationJob = serviceScope.launch {
            var outcome = "completed"
            var errorDetail = ""
            try {
                val worker = TranslationRuntimeFactory(applicationContext).createCsvWorker(
                    onLog = { message ->
                        appendDiagnostic(message)
                        publishEvent(EXTRA_LOG to message)
                    },
                    onProgress = { current, total, label ->
                        runtimeState.updateProgress(current, total, label)
                        updateNotification(label, current, total)
                        publishEvent(EXTRA_CURRENT to current, EXTRA_TOTAL to total, EXTRA_LABEL to label)
                    },
                    onComplete = { publishEvent(EXTRA_COMPLETE to true) }
                )
                worker.run()
            } catch (e: CancellationException) {
                outcome = if (runtimeState.stopRequested) "stopped" else "interrupted"
                throw e
            } catch (e: Exception) {
                outcome = "error"
                val detail = e.message ?: e.javaClass.simpleName
                appendDiagnostic("[ERROR] $detail")
                appendDiagnostic("[ERROR] Tipe exception: ${e.javaClass.name}")
                appendDiagnostic("[ERROR] Stack trace: ${e.stackTraceToString()}")
                errorDetail = detail
                runtimeState.lastError = detail
                publishEvent(EXTRA_LOG to "[ERROR] $detail", EXTRA_ERROR to detail)
                updateNotification("Terjemahan CSV gagal: $detail")
            } finally {
                runtimeState.isRunning = false
                // Jangan biarkan permintaan berhenti menutupi kegagalan CSV.
                val stopped = outcome == "stopped" || (outcome == "completed" && runtimeState.stopRequested)
                val finalStatus = when {
                    outcome == "error" -> "error"
                    outcome == "interrupted" -> "interrupted"
                    stopped -> "stopped"
                    else -> "completed"
                }
                runtimeState.recordTerminal(finalStatus, activeTaskLabel, errorDetail)
                publishEvent(EXTRA_FINISHED to true, EXTRA_STOPPED to stopped, EXTRA_ERROR to errorDetail)
                when (finalStatus) {
                    "stopped" -> updateNotification("Dihentikan. Cache CSV tersimpan.")
                    "error" -> updateNotification("Terjemahan CSV gagal: $errorDetail")
                    "interrupted" -> updateNotification("Proses CSV terputus. Lanjutkan dari cache.")
                    else -> updateNotification("Proses CSV selesai.")
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun publishEvent(vararg extras: Pair<String, Any?>) {
        val intent = Intent(ACTION_EVENT).setPackage(packageName)
        extras.forEach { (key, value) ->
            when (value) {
                is String -> intent.putExtra(key, value)
                is Int -> intent.putExtra(key, value)
                is Boolean -> intent.putExtra(key, value)
            }
        }
        sendBroadcast(intent)
    }

    private fun appendDiagnostic(message: String) {
        val line = "${System.currentTimeMillis()} | $message\n"
        runCatching {
            synchronized(TranslationKeepAliveService::class.java) {
                val file = java.io.File(filesDir, "RPGM_diagnostic_log.txt")
                FileOutputStream(file, true).use { out ->
                    out.write(line.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        }
        // Simpan juga langsung ke folder proyek agar log service tetap tersedia
        // walaupun Activity tidak sedang terbuka. Salinan internal tetap dipertahankan.
        runCatching {
            val storage = ProjectStorage(applicationContext)
            storage.appendTextFile(storage.root(), "RPGM_diagnostic_log.txt", line)
        }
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
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "rpgm_translation_running"
        private const val NOTIFICATION_ID = 2901
        private const val REQUEST_STOP = 2902
        private const val ACTION_STOP = "com.ujang.rpgmkotlin.action.STOP_TRANSLATION"
        const val ACTION_START_JSON = "com.ujang.rpgmkotlin.action.START_JSON_TRANSLATION"
        const val ACTION_START_CSV = "com.ujang.rpgmkotlin.action.START_CSV_TRANSLATION"
        const val ACTION_EVENT = "com.ujang.rpgmkotlin.action.TRANSLATION_EVENT"
        const val EXTRA_LOG = "event_log"
        const val EXTRA_COMPLETE = "event_complete"
        const val EXTRA_ERROR = "event_error"
        const val EXTRA_FINISHED = "event_finished"
        const val EXTRA_STOPPED = "event_stopped"
        const val ACTION_UPDATE_PROGRESS = "com.ujang.rpgmkotlin.action.UPDATE_PROGRESS"
        const val EXTRA_CURRENT = "progress_current"
        const val EXTRA_TOTAL = "progress_total"
        const val EXTRA_LABEL = "progress_label"
    }
}
