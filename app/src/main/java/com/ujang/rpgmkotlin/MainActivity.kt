package com.ujang.rpgmkotlin

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.setPadding
import androidx.documentfile.provider.DocumentFile
import com.google.android.material.tabs.TabLayout
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    // ===================== KONFIGURASI (disamakan dengan Python) =====================
    private val MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
    private var modelIndex = 0
    private var keyIndex = 0

    // Default Widescreen (16:9)
    private var lebarWajah = 62
    private var lebarPolos = 76

    private val UKURAN_BATCH = 10
    private val DELAY_MS = 3000L
    private val JUMLAH_KONTEKS = 5

    private val GAYA = """
        Terjemahkan ke Bahasa Indonesia yang natural, luwes, tidak kaku, dan mudah dimengerti.
        Terjemahkan makna kalimat secara utuh, jangan kata per kata.
        Sesuaikan nada dengan genre, situasi, dan watak pembicara.
        Gunakan kata ganti yang konsisten: aku/kamu untuk akrab, saya/Anda untuk formal.
        Kata 'master' sebagai panggilan kepada majikan atau pemilik menjadi 'tuan';
        jika jelas berarti pengajar atau pelatih, menjadi 'guru'.
        Pertahankan emosi: terkejut, panik, takut, marah, malu, sedih, atau gembira harus terasa.
        Gagap ditulis mengikuti kata hasil terjemahan, misalnya 'I-I can't' menjadi 'A-aku nggak bisa'.
        Pertahankan elipsis, tanda seru, tanda tanya, dan suara yang dipanjangkan sesuai intensitas aslinya.
        Ganti seruan asing dengan seruan Indonesia yang wajar (misalnya 'Eh?!', 'Hah?!', 'Astaga!', 'Kyaa!').
        Jangan menerjemahkan nama karakter.
    """.trimIndent()

    private val POLA_KODE_RPGM = Regex(
        """(\\ [Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})""".replace(" ", "")
    )

    // ===================== STATE =====================
    private var projectUri: Uri? = null
    private var configJob: Job? = null
    private var apiKeys = mutableListOf<String>()
    private val kamus = mutableMapOf<String, String>()
    private val namaKarakter = mutableSetOf<String>()
    private val konteks = mutableListOf<String>()

    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // UI
    private lateinit var logBox: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var btnPilihFolder: Button
    private lateinit var btnTranslate: Button
    private lateinit var btnRapikan: Button
    private lateinit var btnPasang: Button
    private lateinit var btnStop: Button
    @Volatile private var isRunning = false
    @Volatile private var stopFlag = false

    // ===================== SAF =====================
    private val openTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                projectUri = uri
                getSharedPreferences("project_folder", MODE_PRIVATE)
                    .edit().putString("tree_uri", uri.toString()).apply()
            } catch (e: Exception) {
                projectUri = null
                log("[FOLDER ERROR] Izin folder tidak dapat disimpan: ${e.message}")
                Toast.makeText(this@MainActivity, "Izin folder gagal disimpan. Pilih folder kembali.", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            log("Folder proyek dipilih: $uri")
            statusText.text = "Memuat konfigurasi proyek..."
            configJob = scope.launch {
                try {
                    withContext(Dispatchers.IO) { loadKeysAndKamus() }
                    statusText.text = "Folder siap"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    statusText.text = "Folder dipilih"
                    log("[KONFIGURASI ERROR] ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun startTranslationKeepAlive() {
        ContextCompat.startForegroundService(this, Intent(this, TranslationKeepAliveService::class.java))
        log("[SERVICE] Foreground service + CPU wake lock dimulai.")
    }

    private fun stopTranslationKeepAlive() {
        stopService(Intent(this, TranslationKeepAliveService::class.java))
        log("[SERVICE] Layanan latar dihentikan.")
    }

    // ===================== ON CREATE =====================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16)
            setBackgroundColor(0xFFF4F6FA.toInt())
        }

        // Header bergaya desktop Python Suite
        root.addView(TextView(this).apply {
            text = "RPG Maker MV/MZ All-in-One Suite"
            textSize = 19f
            setTextColor(0xFF1A237E.toInt())
            setPadding(4, 8, 4, 2)
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "JSON + Manual + Plugin JS + Teks Tersisa + CSV + Cari Teks"
            textSize = 12f
            setTextColor(0xFF546E7A.toInt())
            setPadding(4, 0, 4, 10)
        })

        btnPilihFolder = Button(this).apply {
            text = "Pilih Folder Utama Game"
            setOnClickListener { openTreeLauncher.launch(null) }
        }
        root.addView(btnPilihFolder, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val btnEksporLog = Button(this).apply {
            text = "EKSPOR LOG DIAGNOSTIK"
            isAllCaps = false
            visibility = android.view.View.VISIBLE
            setOnClickListener {
                val source = java.io.File(filesDir, "RPGM_diagnostic_log.txt")
                val rootFolder = getProjectRoot()
                try {
                    val content = if (source.exists()) source.readText(Charsets.UTF_8)
                        else "Belum ada log aktivitas tersimpan. Jalankan proses terlebih dahulu.\\n"
                    if (rootFolder == null) {
                        Toast.makeText(this@MainActivity, "Folder utama belum dipilih. Tekan PILIH FOLDER UTAMA GAME dahulu.", Toast.LENGTH_LONG).show()
                    } else {
                        val target = rootFolder.findFile("RPGM_diagnostic_log.txt")
                            ?: rootFolder.createFile("text/plain", "RPGM_diagnostic_log.txt")
                        if (target == null) {
                            log("[LOG EKSPOR ERROR] Gagal membuat file pada folder utama: ${rootFolder.uri}")
                            Toast.makeText(this@MainActivity, "Gagal membuat file log. Periksa izin folder utama.", Toast.LENGTH_LONG).show()
                        } else {
                            val output = contentResolver.openOutputStream(target.uri, "wt")
                                ?: throw java.io.IOException("OutputStream tidak tersedia untuk ${target.uri}")
                            output.use { it.write(content.toByteArray(Charsets.UTF_8)); it.flush() }
                            val verify = contentResolver.openInputStream(target.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                            if (verify != content) throw java.io.IOException("Verifikasi isi file gagal setelah penulisan.")
                            log("[LOG EKSPOR] Berhasil: ${target.uri}; byte=${content.toByteArray(Charsets.UTF_8).size}")
                            Toast.makeText(this@MainActivity, "Log tersimpan di folder utama game.", Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: Exception) {
                    log("[LOG EKSPOR ERROR] ${e.javaClass.name}: ${e.message} | URI=${rootFolder?.uri}")
                    Toast.makeText(this@MainActivity, "Ekspor gagal: ${e.javaClass.simpleName}: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
        root.addView(btnEksporLog, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val tabs = TabLayout(this).apply {
            tabMode = TabLayout.MODE_SCROLLABLE
            setBackgroundColor(0xFFE8EAF6.toInt())
        }
        listOf("1. Translate JSON", "2. Scan & Plugin JS", "3. Teks Tersisa", "4. Translate CSV", "5. Cari Teks").forEach {
            tabs.addTab(tabs.newTab().setText(it))
        }
        root.addView(tabs)

        val pages = FrameLayout(this)
        val pageViews = mutableListOf<ScrollView>()
        fun makePage(): LinearLayout {
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(10)
            }
            val scroll = ScrollView(this).apply {
                addView(body)
                visibility = if (pageViews.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            }
            pageViews.add(scroll)
            pages.addView(scroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            return body
        }
        fun description(parent: LinearLayout, value: String) {
            parent.addView(TextView(this).apply {
                text = value
                textSize = 13f
                setTextColor(0xFF455A64.toInt())
                setPadding(8, 8, 8, 12)
            })
        }
        fun action(parent: LinearLayout, label: String, click: () -> Unit) {
            parent.addView(Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { click() }
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 5 })
        }

        // Tab 1 — JSON
        val jsonPage = makePage()
        description(jsonPage, "Terjemahkan database RPG Maker MV/MZ. Kode kontrol RPG Maker dilindungi, dialog dirapikan sesuai ukuran layar, hasil disimpan ke folder hasil/.")
        jsonPage.addView(TextView(this).apply { text = "Ukuran Kotak Dialog"; textSize = 13f; setTextColor(0xFF1A237E.toInt()) })
        val ratio = Spinner(this)
        val ratioOptions = listOf("Portrait (9:16)", "Standar (4:3)", "Widescreen (16:9)")
        ratio.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ratioOptions)
        ratio.setSelection(2)
        ratio.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val values = listOf(32 to 42, 38 to 50, 62 to 76)[position]
                lebarWajah = values.first
                lebarPolos = values.second
                log("[RASIO] ${ratioOptions[position]} (Wajah: ${lebarWajah}, Polos: ${lebarPolos})")
            }
        }
        jsonPage.addView(ratio)
        action(jsonPage, "Mulai Translate JSON") { mulaiTranslate() }
        action(jsonPage, "Rapikan Baris di Folder hasil") { mulaiRapikan() }
        action(jsonPage, "Isi Manual") {
            val pilihan = arrayOf(
                "Isi ARTI kosong otomatis",
                "Samakan sisa gagal = ASLI",
                "Reset semua ARTI (buat backup)",
                "Petunjuk format manual.txt"
            )
            AlertDialog.Builder(this)
                .setTitle("Pengelolaan manual.txt")
                .setItems(pilihan) { _, which ->
                    when (which) {
                        0 -> mulaiIsiManual()
                        1 -> mulaiSamakanManual()
                        2 -> mulaiResetManual()
                        3 -> AlertDialog.Builder(this).setTitle("Format manual.txt")
                            .setMessage("Setiap entri menggunakan format:\n### nomor | nama_file.json\nASLI: teks asli\nARTI: hasil terjemahan\n\nSimpan manual.txt di folder utama proyek. Gunakan tombol Pasang manual.txt setelah pengisian selesai.")
                            .setPositiveButton("Mengerti", null).show()
                    }
                }.show()
        }
        action(jsonPage, "Pengaturan Penerjemah Manual") { showManualTranslatorSettings() }
        action(jsonPage, "Pasang manual.txt ke Folder hasil") { mulaiPasangManual() }

        // Tab 2 — Plugin JS
        val jsPage = makePage()
        description(jsPage, "Scan teks, ekstrak string plugin CNTL_TranslationOverride.js, terjemahkan dengan Gemini, lalu impor kembali. Backup .bak dibuat sebelum file plugin diubah.")
        action(jsPage, "Scan Sisa Inggris") { mulaiScanSisa() }
        action(jsPage, "Ekstrak Plugin JS → teks_plugin.txt") { mulaiEkstrakPluginJs() }
        action(jsPage, "Terjemahkan teks_plugin.txt") { mulaiTerjemahPluginJs() }
        action(jsPage, "Impor TXT → Plugin JS (Backup .bak)") { mulaiImporPluginJs() }

        // Tab 3 — Teks tersisa
        val sisaPage = makePage()
        description(sisaPage, "Terjemahkan teks misi dan naskah scenario/*.sl yang belum tercakup database utama.")
        action(sisaPage, "Terjemahkan Misi + Naskah .sl") { mulaiTerjemahTeksTersisa() }

        // Tab 4 — CSV
        val csvPage = makePage()
        description(csvPage, "Terjemahkan kolom en pada game_messages.csv, ulangi baris yang belum berhasil, periksa dialog panjang, lalu pasang atau pulihkan file dengan backup.")
        action(csvPage, "1. Mulai Translate CSV") { mulaiTranslateCsv() }
        action(csvPage, "2. Coba Ulang yang Belum Berhasil") { mulaiTranslateCsv() }
        action(csvPage, "3. Cek Dialog CSV Kepanjangan") { cekCsvKepanjangan() }
        action(csvPage, "4. Pasang CSV ke Game (Backup)") { pasangCsvKeGame() }
        action(csvPage, "5. Kembalikan CSV Asli") { pulihkanCsvAsli() }

        // Tab 5 — Cari teks
        val cariPage = makePage()
        description(cariPage, "Cari kata atau kalimat pada file JSON, JS, CSV, TXT, HTML, dan naskah .sl. Hasil disimpan ke hasil_pencarian.txt.")
        action(cariPage, "Mulai Cari Teks") { dialogCariTeks() }


        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                pageViews.forEachIndexed { index, view ->
                    view.visibility = if (index == tab.position) android.view.View.VISIBLE else android.view.View.GONE
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        root.addView(pages, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.52f
        ))

        val processTitle = TextView(this).apply {
            text = "Proses"
            textSize = 13f
            setTextColor(0xFF1A237E.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        root.addView(processTitle)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        root.addView(progressBar)
        root.addView(Button(this).apply {
            text = "Hentikan Aman"
            isAllCaps = false
            setTextColor(0xFFB71C1C.toInt())
            setOnClickListener {
                if (isRunning) { stopFlag = true; log("[INFO] Berhenti setelah batch aktif selesai...") }
                else log("[INFO] Tidak ada proses berjalan.")
            }
        })

        statusText = TextView(this).apply {
            text = "Siap • Pilih Folder Utama Game"
            textSize = 12f
            setTextColor(0xFF37474F.toInt())
            setPadding(2, 6, 2, 6)
        }
        root.addView(statusText)

        root.addView(TextView(this).apply {
            text = "Log Aktivitas & Progres"
            textSize = 13f
            setTextColor(0xFF1A237E.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        logBox = TextView(this).apply {
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(12)
            setTextColor(0xFF263238.toInt())
            setTextIsSelectable(true)
        }
        val logScroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(logBox, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        root.addView(logScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.48f
        ))
        setContentView(root)

        log("=== RPG Maker MV/MZ All-in-One Suite v2.9 Android ===")
        val savedTreeUri = getSharedPreferences("project_folder", MODE_PRIVATE)
            .getString("tree_uri", null)
        if (!savedTreeUri.isNullOrBlank()) {
            val restoredUri = runCatching { Uri.parse(savedTreeUri) }.getOrNull()
            val hasPersistedGrant = restoredUri != null &&
                contentResolver.persistedUriPermissions.any { permission ->
                    permission.uri == restoredUri && permission.isReadPermission && permission.isWritePermission
                }
            if (restoredUri != null && hasPersistedGrant) {
                projectUri = restoredUri
                log("[FOLDER] Izin folder proyek sebelumnya ditemukan.")
                statusText.text = "Memeriksa folder proyek..."
                configJob = scope.launch {
                    try {
                        val folderStatus = withContext(Dispatchers.IO) {
                            val root = DocumentFile.fromTreeUri(this@MainActivity, restoredUri)
                                ?: throw IllegalStateException("URI folder tidak dapat dibuka.")
                            if (!root.exists() || !root.isDirectory || !root.canRead()) {
                                throw IllegalStateException("Folder tidak ditemukan atau izin baca tidak tersedia.")
                            }
                            val checkpointFolder = root.findFile("temp_checkpoint")
                            val checkpointCount = checkpointFolder?.listFiles()
                                ?.count { it.isFile && it.name?.endsWith(".json", true) == true } ?: 0
                            val resultFolder = root.findFile("hasil")
                            val resultCount = resultFolder?.listFiles()
                                ?.count { it.isFile && it.name?.endsWith(".json", true) == true } ?: 0
                            Triple(root.name ?: "folder proyek", checkpointCount, resultCount)
                        }
                        withContext(Dispatchers.IO) { loadKeysAndKamus() }
                        statusText.text = "Folder siap"
                        log("[FOLDER] ${folderStatus.first} berhasil dipulihkan dan dapat dibaca.")
                        log("[CHECKPOINT] Ditemukan ${folderStatus.second} file checkpoint JSON di temp_checkpoint; ${folderStatus.third} file JSON di hasil.")
                        if (folderStatus.second > 0) {
                            log("[CHECKPOINT] Data checkpoint dipertahankan. Jalankan Translate JSON untuk melanjutkan proses.")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        statusText.text = "Folder perlu dipilih ulang"
                        projectUri = null
                        log("[FOLDER ERROR] Folder tersimpan tidak dapat diakses: ${e.message ?: e.javaClass.simpleName}. Pilih folder kembali; data tidak dihapus.")
                    }
                }
            } else {
                log("[FOLDER] Izin folder lama tidak tersedia. Pilih folder utama game kembali; data proyek tidak dihapus.")
                statusText.text = "Pilih Folder Utama Game"
            }
        } else {
            log("Pilih folder game, lalu jalankan tombol proses.")
        }
        log("Modul RPGM Suite Android siap.")
    }

    // ===================== HELPER FILE (SAF) =====================
    private fun getProjectRoot(): DocumentFile? {
        val uri = projectUri ?: return null
        return DocumentFile.fromTreeUri(this, uri)
    }

    private fun findFile(name: String): DocumentFile? {
        return getProjectRoot()?.findFile(name)
    }

    private fun findOrCreateFolder(name: String): DocumentFile? {
        val root = getProjectRoot() ?: return null
        return root.findFile(name) ?: root.createDirectory(name)
    }

    private fun readTextFile(name: String): String? {
        val file = findFile(name) ?: return null
        if (file.length() > 32L * 1024L * 1024L) {
            log("[FILE] $name terlalu besar untuk dibaca (maksimal 32 MB).")
            return null
        }
        return try {
            val bytes = bacaByteTerbatas(file, 32 * 1024 * 1024) ?: run {
                log("[FILE] $name tidak terbaca atau melebihi batas 32 MB.")
                return null
            }
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            log("[FILE] Gagal membaca $name: ${e.message}")
            null
        }
    }

    private fun writeTextFile(folder: DocumentFile?, name: String, content: String): Boolean {
        if (folder == null) return false
        return try {
            val file = folder.findFile(name) ?: folder.createFile("text/plain", name) ?: return false
            val bytes = content.toByteArray(Charsets.UTF_8)
            val written = contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
                true
            } ?: false
            if (!written) return false
            val verified = bacaByteTerbatas(file, 32 * 1024 * 1024)
            verified != null && verified.contentEquals(bytes)
        } catch (e: Exception) {
            log("[FILE] Gagal menulis/verifikasi $name: ${e.message}")
            false
        }
    }

    private val diagnosticLock = Any()

    private fun catatLogPermanen(msg: String) {
        try {
            synchronized(diagnosticLock) {
                val file = java.io.File(filesDir, "RPGM_diagnostic_log.txt")
                java.io.FileOutputStream(file, true).use { out ->
                    out.write(("${System.currentTimeMillis()} | ${msg}\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        } catch (_: Exception) {
            // Logging tidak boleh menghentikan proses utama.
        }
    }

    private fun eksporLogDiagnostik(alasan: String) {
        try {
            val file = java.io.File(filesDir, "RPGM_diagnostic_log.txt")
            val existing = if (file.exists()) file.readText(Charsets.UTF_8) else ""
            val report = buildString {
                append("=== RPGM SUITE DIAGNOSTIC REPORT ===\n")
                append("Waktu ekspor: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}\n")
                append("Versi Android: ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n")
                append("Perangkat: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n")
                append("Alasan ekspor: $alasan\n")
                append("Folder proyek dipilih: ${projectUri != null}\n")
                append("URI proyek: ${projectUri?.toString() ?: "tidak tersedia"}\n")
                append("API key terdeteksi: ${apiKeys.size} (nilai key tidak dicatat)\n")
                append("===================================\n")
                append(existing)
            }
            val root = getProjectRoot()
            val exported = root != null && writeTextFile(root, "RPGM_diagnostic_log.txt", report)
            if (exported) {
                runOnUiThread { Toast.makeText(this, "Log diagnostik tersimpan di folder game: RPGM_diagnostic_log.txt", Toast.LENGTH_LONG).show() }
            } else {
                // Salinan internal tetap tersedia walau folder proyek menolak penulisan.
                runOnUiThread { Toast.makeText(this, "Log tersimpan di penyimpanan internal aplikasi, tetapi gagal diekspor ke folder game.", Toast.LENGTH_LONG).show() }
            }
        } catch (_: Exception) {
            // Jangan biarkan kegagalan ekspor log menutupi error asli.
        }
    }

    private fun log(msg: String) {
        catatLogPermanen(msg)
        // Simpan salinan ke folder game otomatis setiap ada error penting.
        // Tidak bergantung pada tombol ekspor yang mungkin tidak terlihat di layar.
        if (msg.contains("[ERROR]", ignoreCase = true) ||
            msg.contains("checkpoint", ignoreCase = true) && msg.contains("gagal", ignoreCase = true)) {
            val reason = msg.take(300)
            scope.launch(Dispatchers.IO) {
                eksporLogDiagnostik("Error otomatis: $reason")
            }
        }
        runOnUiThread {
            logBox.append("${msg}\n")
            val lines = logBox.text?.toString()?.lines().orEmpty()
            if (lines.size > 500) {
                logBox.setText(lines.takeLast(500).joinToString("\n"))
                logBox.append("\n")
            }
            logBox.post {
                (logBox.parent as? ScrollView)?.fullScroll(android.view.View.FOCUS_DOWN)
            }
        }
    }

    private fun showTaskPopup(title: String, message: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(title)
                    .setMessage(message)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun setProgress(current: Int, total: Int, label: String = "") {
        runOnUiThread {
            if (total > 0) {
                progressBar.progress = (current * 100 / total).coerceIn(0, 100)
            }
            statusText.text = if (label.isNotEmpty()) label else "$current / $total"
        }
    }

    // ===================== LOAD KEY & KAMUS =====================
    private fun loadKeysAndKamus() {
        // api_keys.txt
        val keyContent = readTextFile("api_keys.txt")
        apiKeys.clear()
        if (keyContent != null) {
            apiKeys.addAll(
                keyContent.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("MASUKKAN_") }
            )
            log("Loaded ${apiKeys.size} API key(s)")
        } else {
            log("[!] api_keys.txt tidak ditemukan")
        }

        // kamus.txt
        kamus.clear()
        val kamusContent = readTextFile("kamus.txt")
        if (kamusContent != null) {
            kamusContent.lines().forEach { line ->
                if ("=" in line && !line.trimStart().startsWith("#")) {
                    val parts = line.split("=", limit = 2)
                    if (parts.size == 2) {
                        val k = parts[0].trim()
                        val v = parts[1].trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) {
                            kamus[k] = v
                        }
                    }
                }
            }
            log("Loaded ${kamus.size} entri kamus")
        }

        // Actors.json untuk nama karakter
        namaKarakter.clear()
        val dataFolder = gameFolder("data")
        val actorsFile = dataFolder?.findFile("Actors.json")
        if (actorsFile != null) {
            try {
                val json = contentResolver.openInputStream(actorsFile.uri)?.use {
                    JsonParser.parseReader(InputStreamReader(it, Charsets.UTF_8))
                }
                if (json != null && json.isJsonArray) {
                    json.asJsonArray.forEach { el ->
                        if (el.isJsonObject) {
                            val name = el.asJsonObject.get("name")?.asString?.trim()
                            if (!name.isNullOrEmpty()) namaKarakter.add(name)
                        }
                    }
                    log("Loaded ${namaKarakter.size} nama karakter")
                }
            } catch (e: Exception) {
                log("[!] Gagal baca Actors.json: ${e.message}")
            }
        }
    }

    // ===================== PROTEKSI KODE =====================
    private fun amankanKode(teks: String): Pair<String, List<String>> {
        val daftar = mutableListOf<String>()
        val hasil = POLA_KODE_RPGM.replace(teks) { match ->
            daftar.add(match.value)
            "[[KODE_${daftar.size - 1}]]"
        }
        return hasil to daftar
    }

    private fun pulihkanKode(teks: String, daftar: List<String>): String {
        var hasil = teks
        daftar.forEachIndexed { idx, kode ->
            val pola = Regex("""\[\[\s*KODE_$idx\s*\]\]""", RegexOption.IGNORE_CASE)
            hasil = pola.replace(hasil, kode)
        }
        return hasil
    }

    private fun kodeLengkap(hasil: String, daftar: List<String>): Boolean {
        return daftar.indices.all { i ->
            Regex("""\[\[\s*KODE_$i\s*\]\]""", RegexOption.IGNORE_CASE).containsMatchIn(hasil)
        }
    }

    // ===================== BUNGKUS BARIS =====================
    private fun bungkusBarisPintar(teks: String, lebarMaks: Int): String {
        val hasil = mutableListOf<String>()
        for (paragraf in teks.split("\n")) {
            val polos = POLA_KODE_RPGM.replace(paragraf, "")
            if (polos.length <= lebarMaks) {
                hasil.add(paragraf)
                continue
            }
            val kata = paragraf.split(" ")
            val barisSekarang = mutableListOf<String>()
            var panjangVisual = 0
            for (k in kata) {
                val pjg = POLA_KODE_RPGM.replace(k, "").length
                val spasi = if (barisSekarang.isEmpty()) 0 else 1
                if (panjangVisual + spasi + pjg <= lebarMaks) {
                    barisSekarang.add(k)
                    panjangVisual += spasi + pjg
                } else {
                    if (barisSekarang.isNotEmpty()) {
                        hasil.add(barisSekarang.joinToString(" "))
                    }
                    barisSekarang.clear()
                    barisSekarang.add(k)
                    panjangVisual = pjg
                }
            }
            if (barisSekarang.isNotEmpty()) {
                hasil.add(barisSekarang.joinToString(" "))
            }
        }
        return hasil.joinToString("\n")
    }

    private fun rapikanHasil(teksAsli: String, teksHasil: String, lebarMaks: Int?): String {
        var hasil = teksHasil.trim()
        if (hasil.startsWith("```") && hasil.endsWith("```")) {
            val lines = hasil.lines()
            if (lines.size >= 3) {
                hasil = lines.subList(1, lines.size - 1).joinToString("\n").trim()
            }
        }
        hasil = Regex("""\[\[\s*KODE_\d+\s*\]\]""", RegexOption.IGNORE_CASE).replace(hasil, "")
        if (hasil.isBlank()) return teksAsli
        if (lebarMaks != null) {
            hasil = bungkusBarisPintar(hasil, lebarMaks)
        }
        return hasil
    }

    // ===================== API CALL =====================
    private suspend fun panggilGemini(prompt: String, modeJson: Boolean = false): String? {
        if (apiKeys.isEmpty()) {
            log("[!] Tidak ada API key")
            return null
        }

        return withContext(Dispatchers.IO) {
            var transientRetries = 0
            var keyAttempts = 0
            val maxKeyAttempts = apiKeys.size * MODELS.size

            while (keyAttempts < maxKeyAttempts) {
                currentCoroutineContext().ensureActive()
                val model = MODELS[modelIndex]
                val key = apiKeys[keyIndex]
                val bodyJson = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                    put("safetySettings", JSONArray().apply {
                        listOf(
                            "HARM_CATEGORY_HARASSMENT",
                            "HARM_CATEGORY_HATE_SPEECH",
                            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                            "HARM_CATEGORY_DANGEROUS_CONTENT"
                        ).forEach {
                            put(JSONObject().put("category", it).put("threshold", "BLOCK_NONE"))
                        }
                    })
                    if (modeJson) {
                        put("generationConfig", JSONObject().apply {
                            put("responseMimeType", "application/json")
                            put("responseSchema", JSONObject().apply {
                                put("type", "ARRAY")
                                put("items", JSONObject().put("type", "STRING"))
                            })
                        })
                    }
                }
                val request = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    .addHeader("x-goog-api-key", key)
                    .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                var retrySameKey = false
                try {
                    val (httpCode, responseBody) = client.newCall(request).execute().use { response ->
                        response.code to response.body?.string().orEmpty()
                    }
                    when {
                        httpCode == 200 -> {
                            if (responseBody.isBlank()) {
                                log("[API] Respons kosong dari $model.")
                                return@withContext null
                            }
                            val json = JSONObject(responseBody)
                            val candidates = json.optJSONArray("candidates")
                            val content = candidates?.optJSONObject(0)?.optJSONObject("content")
                            val parts = content?.optJSONArray("parts")
                            if (parts == null) {
                                val reason = candidates?.optJSONObject(0)?.optString("finishReason").orEmpty()
                                log("[API] Tidak ada teks hasil. Alasan: ${reason.ifBlank { "respons tidak lengkap" }}")
                                return@withContext null
                            }
                            val result = buildString {
                                for (i in 0 until parts.length()) {
                                    val part = parts.optJSONObject(i) ?: continue
                                    if (!part.optBoolean("thought", false)) append(part.optString("text", ""))
                                }
                            }.trim()
                            if (result.isBlank()) return@withContext null
                            delay(DELAY_MS)
                            return@withContext result
                        }
                        httpCode == 401 || httpCode == 403 -> {
                            val detail = try {
                                JSONObject(responseBody).optJSONObject("error")?.optString("message").orEmpty()
                            } catch (_: Exception) { "" }
                            log("[Key ${keyIndex + 1}] HTTP $httpCode pada $model: ${detail.ifBlank { "key ditolak atau API belum diizinkan" }.take(220)}; mencoba key berikutnya.")
                            transientRetries = 0
                        }
                        httpCode == 429 -> {
                            // Kuota/rate limit: coba kombinasi key-model berikutnya tanpa jeda
                            // panjang. Pesan Google membantu membedakan kuota, billing, dan rate.
                            val detail = try {
                                JSONObject(responseBody).optJSONObject("error")?.optString("message").orEmpty()
                            } catch (_: Exception) { "" }
                            log("[429] Key ${keyIndex + 1} / $model dibatasi: ${detail.ifBlank { "kuota atau batas permintaan tercapai" }.take(220)}. Beralih ke kombinasi berikutnya.")
                            transientRetries = 0
                        }
                        httpCode in 500..599 || httpCode == 408 -> {
                            if (transientRetries < 3) {
                                transientRetries++
                                log("[API] Server sementara bermasalah (HTTP $httpCode); percobaan ulang ${transientRetries}/3.")
                                delay(3000L * (1L shl (transientRetries - 1)))
                                retrySameKey = true
                            } else {
                                log("[API] HTTP $httpCode tetap gagal setelah percobaan ulang.")
                                transientRetries = 0
                            }
                        }
                        else -> {
                            log("[API] HTTP $httpCode: ${responseBody.take(300).ifBlank { "permintaan ditolak" }}")
                            return@withContext null
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // DNS/host tidak ditemukan bukan masalah API key. Hentikan segera
                    // agar tidak mengulang permintaan yang sama ke semua key.
                    var cause: Throwable? = e
                    var dnsFailure = false
                    var connectionFailure = false
                    while (cause != null) {
                        if (cause is UnknownHostException) dnsFailure = true
                        if (cause is ConnectException) connectionFailure = true
                        cause = cause.cause
                    }
                    if (dnsFailure) {
                        log("[!] DNS tidak dapat menemukan generativelanguage.googleapis.com. Periksa internet, DNS pribadi, atau VPN. Ini bukan bukti API key bermasalah; hentikan rotasi key.")
                        return@withContext null
                    }
                    if (transientRetries < 3) {
                        transientRetries++
                        val jenis = if (connectionFailure) "server tidak menerima koneksi" else "koneksi/jaringan bermasalah"
                        log("[API] $jenis; percobaan ulang ${transientRetries}/3: ${e.message}")
                        delay(3000L * (1L shl (transientRetries - 1)))
                        retrySameKey = true
                    } else {
                        log("[!] Koneksi gagal setelah percobaan ulang: ${e.message}; lanjut ke key/model berikutnya.")
                        transientRetries = 0
                    }
                }
                if (retrySameKey) continue

                // Rotasi key/model dilakukan secara iteratif agar tidak menumpuk pemanggilan rekursif.
                keyAttempts++
                if (keyIndex + 1 < apiKeys.size) {
                    keyIndex++
                } else if (modelIndex + 1 < MODELS.size) {
                    modelIndex++
                    keyIndex = 0
                    log("[MODEL] Beralih ke ${MODELS[modelIndex]}")
                } else {
                    break
                }
            }
            // Reset rotasi agar pemanggilan batch berikutnya mencoba semua key/model lagi.
            keyIndex = 0
            modelIndex = 0
            log("[API] Semua key/model yang tersedia sudah dicoba.")
            null
        }
    }

    private suspend fun translateSingle(text: String, lebarMaks: Int?, failedTexts: MutableList<String>? = null): String {
        if (text.isBlank()) return text
        val kunci = text.trim()
        if (kamus.containsKey(kunci)) return kamus[kunci]!!
        if (namaKarakter.contains(kunci)) return text

        val (aman, daftarKode) = amankanKode(text)

        val info = buildString {
            val istilah = kamus.filter { it.key.lowercase() in text.lowercase() }
                .map { "${it.key} = ${it.value}" }
            if (istilah.isNotEmpty()) append("KAMUS WAJIB: ${istilah.joinToString("; ")}\n")
            val nama = namaKarakter.filter { it.lowercase() in text.lowercase() }
            if (nama.isNotEmpty()) append("NAMA KARAKTER (jangan diubah): ${nama.joinToString(", ")}\n")
            if (konteks.isNotEmpty()) {
                append("DIALOG SEBELUMNYA: ${gson.toJson(konteks)}\n")
            }
        }

        val prompt = """
            Kamu adalah penerjemah video game profesional. Terjemahkan teks game berikut. $GAYA
            $info
            ATURAN KETAT:
            1. Pertahankan pemisahan baris (Enter) yang ada.
            2. DILARANG KERAS mengubah, menghapus, atau menerjemahkan token [[KODE_0]], [[KODE_1]], dst.
            3. Berikan HANYA hasil terjemahannya saja tanpa penjelasan:

            $aman
        """.trimIndent()

        val mentah = panggilGemini(prompt) ?: run {
            if (failedTexts != null && text !in failedTexts) failedTexts.add(text)
            return text
        }

        if (!kodeLengkap(mentah, daftarKode)) {
            log("[!] Token kode hilang, pertahankan asli")
            if (failedTexts != null && text !in failedTexts) failedTexts.add(text)
            return text
        }

        val pulih = pulihkanKode(mentah, daftarKode)
        return rapikanHasil(text, pulih, lebarMaks)
    }

    private suspend fun translateBatch(items: List<Pair<String, Int?>>, failedTexts: MutableList<String>? = null): List<String> {
        if (items.isEmpty()) return emptyList()
        if (items.size == 1) return listOf(translateSingle(items[0].first, items[0].second, failedTexts))

        val amanList = mutableListOf<String>()
        val petaKode = mutableListOf<List<String>>()

        items.forEach { (teks, _) ->
            val (aman, kode) = amankanKode(teks)
            amanList.add(aman)
            petaKode.add(kode)
        }

        val info = buildString {
            val gabung = items.joinToString("\n") { it.first }
            val istilah = kamus.filter { it.key.lowercase() in gabung.lowercase() }
                .map { "${it.key} = ${it.value}" }
            if (istilah.isNotEmpty()) append("KAMUS WAJIB: ${istilah.joinToString("; ")}\n")
        }

        val prompt = """
            Kamu adalah penerjemah video game profesional. Terjemahkan setiap elemen array JSON berikut agar menyatu dengan alur cerita. $GAYA
            $info
            ATURAN KETAT:
            1. Balas dengan array JSON berisi tepat ${amanList.size} string, urutannya sama.
            2. Jangan menggabungkan atau menghapus elemen. Pertahankan pemisahan baris.
            3. DILARANG KERAS mengubah, menghapus, atau menerjemahkan token [[KODE_0]], [[KODE_1]], dst.

            ${gson.toJson(amanList)}
        """.trimIndent()

        val mentah = panggilGemini(prompt, modeJson = true)
        if (mentah == null) {
            log("[INFO] Batch gagal, fallback ke single...")
            return items.map { translateSingle(it.first, it.second, failedTexts) }
        }

        return try {
            val hasilList: List<String> = gson.fromJson(mentah, object : TypeToken<List<String>>() {}.type)
            if (hasilList.size != items.size) {
                log("[INFO] Jumlah tidak cocok, bagi dua...")
                val mid = items.size / 2
                return translateBatch(items.subList(0, mid), failedTexts) + translateBatch(items.subList(mid, items.size), failedTexts)
            }

            hasilList.mapIndexed { idx, h ->
                val (asli, lebar) = items[idx]
                val kode = petaKode[idx]
                if (kamus.containsKey(asli.trim()) || namaKarakter.contains(asli.trim())) {
                    kamus[asli.trim()] ?: asli
                } else if (h.isBlank() || !kodeLengkap(h, kode)) {
                    log("[API] Hasil batch kosong atau token kode tidak lengkap; coba ulang satu per satu.")
                    translateSingle(asli, lebar, failedTexts)
                } else {
                    rapikanHasil(asli, pulihkanKode(h, kode), lebar)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("[INFO] Parse batch gagal, fallback single")
            items.map { translateSingle(it.first, it.second) }
        }
    }

    // ===================== KUMPULKAN TARGET (disederhanakan dari Python) =====================
    data class Target(
        val teks: String,
        val lebar: Int?,
        val apply: (String) -> Unit
    )

    private fun kumpulkanTargetEventList(list: JsonArray, targets: MutableList<Target>) {
        var i = 0
        while (i < list.size()) {
            val cmd = list[i].asJsonObject
            val code = cmd.get("code")?.asInt ?: -1
            val params = cmd.getAsJsonArray("parameters") ?: JsonArray()

            when (code) {
                401 -> {
                    if (params.size() > 0 && params[0].isJsonPrimitive) {
                        val grup = mutableListOf(cmd)
                        val teksGabung = mutableListOf(params[0].asString)
                        var j = i + 1
                        while (j < list.size()) {
                            val next = list[j].asJsonObject
                            if (next.get("code")?.asInt == 401) {
                                val np = next.getAsJsonArray("parameters")
                                if (np != null && np.size() > 0 && np[0].isJsonPrimitive) {
                                    grup.add(next)
                                    teksGabung.add(np[0].asString)
                                    j++
                                    continue
                                }
                            }
                            break
                        }
                        val blok = teksGabung.joinToString("\n")
                        if (blok.isNotBlank()) {
                            var adaWajah = false
                            if (i > 0) {
                                val prev = list[i - 1].asJsonObject
                                if (prev.get("code")?.asInt == 101) {
                                    val p = prev.getAsJsonArray("parameters")
                                    if (p != null && p.size() > 0 && p[0].asString.isNotBlank()) {
                                        adaWajah = true
                                    }
                                }
                            }
                            val batas = if (adaWajah) lebarWajah else lebarPolos
                            targets.add(Target(blok, batas) { hasil ->
                                val bersih = hasil.split(Regex("\\s+")).joinToString(" ")
                                val baris = bungkusBarisPintar(bersih, batas).lines()
                                val barisFinal = baris.toMutableList()
                                while (barisFinal.size < grup.size) barisFinal.add("")
                                grup.forEachIndexed { idx, item ->
                                    val p = item.getAsJsonArray("parameters") ?: JsonArray()
                                    val newParams = JsonArray()
                                    newParams.add(barisFinal[idx])
                                    for (k in 1 until p.size()) newParams.add(p[k])
                                    item.add("parameters", newParams)
                                }
                                val posisiAkhir = list.indexOf(grup.last()) + 1
                                val extraCommands = barisFinal.drop(grup.size).map { line ->
                                    JsonObject().apply {
                                        addProperty("code", 401)
                                        addProperty("indent", grup.last().get("indent")?.asInt ?: 0)
                                        add("parameters", JsonArray().apply { add(line) })
                                    }
                                }
                                if (extraCommands.isNotEmpty()) {
                                    val rebuilt = JsonArray()
                                    for (position in 0..list.size()) {
                                        if (position == posisiAkhir) extraCommands.forEach { rebuilt.add(it) }
                                        if (position < list.size()) rebuilt.add(list[position])
                                    }
                                    while (list.size() > 0) list.remove(list.size() - 1)
                                    rebuilt.forEach { list.add(it) }
                                }
                            })
                        }
                        i = j
                        continue
                    }
                }
                108 -> {
                    if (params.size() > 0 && params[0].isJsonPrimitive && params[0].asString == "選択肢ヘルプ") {
                        var j = i + 1
                        while (j < list.size()) {
                            val help = list[j].asJsonObject
                            if (help.get("code")?.asInt != 408) break
                            val hp = help.getAsJsonArray("parameters")
                            if (hp != null && hp.size() > 0 && hp[0].isJsonPrimitive && hp[0].asString.isNotBlank()) {
                                val text = hp[0].asString
                                targets.add(Target(text, null) { result -> hp.set(0, com.google.gson.JsonPrimitive(result)) })
                            }
                            j++
                        }
                        i = j
                        continue
                    }
                }
                405 -> {
                    if (params.size() > 0 && params[0].isJsonPrimitive && params[0].asString.isNotBlank()) {
                        val teks = params[0].asString
                        targets.add(Target(teks, lebarPolos) { hasil ->
                            val newParams = JsonArray()
                            newParams.add(hasil)
                            for (k in 1 until params.size()) newParams.add(params[k])
                            cmd.add("parameters", newParams)
                        })
                    }
                }
                102 -> {
                    if (params.size() > 0 && params[0].isJsonArray) {
                        val pilihan = params[0].asJsonArray
                        for (idx in 0 until pilihan.size()) {
                            if (pilihan[idx].isJsonPrimitive && pilihan[idx].asString.isNotBlank()) {
                                val teks = pilihan[idx].asString
                                val index = idx
                                targets.add(Target(teks, null) { hasil ->
                                    pilihan.set(index, com.google.gson.JsonPrimitive(hasil))
                                })
                            }
                        }
                    }
                }
                101 -> {
                    if (params.size() > 4 && params[4].isJsonPrimitive && params[4].asString.isNotBlank()) {
                        val teks = params[4].asString
                        targets.add(Target(teks, null) { hasil ->
                            val newParams = JsonArray()
                            for (k in 0 until params.size()) {
                                if (k == 4) newParams.add(hasil) else newParams.add(params[k])
                            }
                            cmd.add("parameters", newParams)
                        })
                    }
                }
            }
            i++
        }
    }

    private fun kumpulkanSemuaTarget(filename: String, data: JsonElement): List<Target> {
        val targets = mutableListOf<Target>()

        when {
            filename.startsWith("Map") && filename != "MapInfos.json" && data.isJsonObject -> {
                val obj = data.asJsonObject
                obj.get("displayName")?.asString?.takeIf { it.isNotBlank() }?.let { dn ->
                    targets.add(Target(dn, null) { hasil ->
                        obj.addProperty("displayName", hasil)
                    })
                }
                obj.getAsJsonArray("events")?.forEach { ev ->
                    if (ev.isJsonObject) {
                        ev.asJsonObject.getAsJsonArray("pages")?.forEach { page ->
                            if (page.isJsonObject) {
                                page.asJsonObject.getAsJsonArray("list")?.let {
                                    kumpulkanTargetEventList(it, targets)
                                }
                            }
                        }
                    }
                }
            }
            filename == "CommonEvents.json" && data.isJsonArray -> {
                data.asJsonArray.forEach { ev ->
                    if (ev.isJsonObject) ev.asJsonObject.getAsJsonArray("list")?.let { kumpulkanTargetEventList(it, targets) }
                }
            }
            filename == "scenario.json" && data.isJsonObject -> {
                data.asJsonObject.entrySet().forEach { entry ->
                    if (entry.value.isJsonArray) kumpulkanTargetEventList(entry.value.asJsonArray, targets)
                }
            }
            filename == "Troops.json" && data.isJsonArray -> {
                data.asJsonArray.forEach { troop ->
                    if (troop.isJsonObject) troop.asJsonObject.getAsJsonArray("pages")?.forEach { page ->
                        if (page.isJsonObject) page.asJsonObject.getAsJsonArray("list")?.let { kumpulkanTargetEventList(it, targets) }
                    }
                }
            }
            filename == "System.json" && data.isJsonObject -> {
                val system = data.asJsonObject
                val terms = system.getAsJsonObject("terms")
                val arrays = mutableListOf<JsonArray>()
                listOf("basic", "commands", "params").forEach { key -> terms?.getAsJsonArray(key)?.let { arrays.add(it) } }
                listOf("elements", "skillTypes", "weaponTypes", "armorTypes", "equipTypes").forEach { key -> system.getAsJsonArray(key)?.let { arrays.add(it) } }
                arrays.forEach { array ->
                    for (idx in 0 until array.size()) if (array[idx].isJsonPrimitive && array[idx].asString.isNotBlank()) {
                        val text = array[idx].asString
                        targets.add(Target(text, null) { result -> array.set(idx, com.google.gson.JsonPrimitive(result)) })
                    }
                }
                terms?.getAsJsonObject("messages")?.entrySet()?.forEach { entry ->
                    if (entry.value.isJsonPrimitive && entry.value.asString.isNotBlank()) {
                        val text = entry.value.asString
                        targets.add(Target(text, null) { result -> terms.getAsJsonObject("messages").addProperty(entry.key, result) })
                    }
                }
            }
            data.isJsonArray -> {
                val keys = listOf("name", "nickname", "profile", "description", "message1", "message2", "message3", "message4")
                data.asJsonArray.forEach { item ->
                    if (item.isJsonObject) {
                        val obj = item.asJsonObject
                        keys.forEach { key ->
                            obj.get(key)?.asString?.takeIf { it.isNotBlank() }?.let { teks ->
                                val bungkus = if (key in listOf("description", "profile")) lebarPolos else null
                                targets.add(Target(teks, bungkus) { hasil ->
                                    obj.addProperty(key, hasil)
                                })
                            }
                        }
                    }
                }
            }
        }

        // Filter hanya yang punya teks nyata (bukan hanya kode)
        return targets.filter {
            POLA_KODE_RPGM.replace(it.teks, "").isNotBlank()
        }
    }

    // ===================== PROSES UTAMA =====================
    private fun mulaiTranslate() {
        if (isRunning) {
            Toast.makeText(this, "Sedang berjalan", Toast.LENGTH_SHORT).show()
            return
        }
        if (projectUri == null) {
            Toast.makeText(this, "Pilih Folder Proyek dulu", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        stopFlag = false
        startTranslationKeepAlive()
        scope.launch {
            try {
                // Tunggu pemuatan konfigurasi dari pemilihan folder agar tidak terjadi race.
                configJob?.join()
                // Muat ulang agar perubahan api_keys.txt dan kamus.txt selalu terbaca.
                withContext(Dispatchers.IO) { loadKeysAndKamus() }
                if (apiKeys.isEmpty()) {
                    gagal = true
                    Toast.makeText(this@MainActivity, "api_keys.txt kosong / tidak ditemukan", Toast.LENGTH_LONG).show()
                    statusText.text = "API key belum tersedia"
                    showTaskPopup("Translate tidak dapat dimulai", "api_keys.txt kosong atau tidak ditemukan. Periksa file tersebut di folder utama proyek.")
                    return@launch
                }
                prosesTranslate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[ERROR] $detail")
                log("[ERROR] Tipe exception: ${e.javaClass.name}")
                log("[ERROR] Stack trace: " + e.stackTraceToString())
                eksporLogDiagnostik("Translate gagal: $detail")
                showTaskPopup("Translate mengalami error", "$detail\\n\\nLaporan RPGM_diagnostic_log.txt disimpan di folder game jika izin penyimpanan mengizinkan.")
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
                statusText.text = if (stopFlag) "Dihentikan" else "Selesai"
                if (stopFlag) showTaskPopup("Translate dihentikan", "Proses dihentikan. Jalankan kembali untuk melanjutkan dari checkpoint.")
            }
        }
    }

    private suspend fun prosesTranslate() {
        withContext(Dispatchers.IO) {
            prosesTranslateIo()
        }
    }

    private suspend fun prosesTranslateIo() {
        val dataFolder = gameFolder("data") ?: run {
            log("[!] Folder data/ atau www/data/ tidak ditemukan")
            return
        }
        val hasilFolder = findOrCreateFolder("hasil") ?: return
        val ckptFolder = findOrCreateFolder("temp_checkpoint") ?: run {
            log("[!] Folder temp_checkpoint tidak bisa dibuat")
            return
        }
        val files = dataFolder.listFiles()
            ?.filter { it.isFile && it.name?.endsWith(".json", true) == true }
            ?.sortedBy { it.name } ?: emptyList()
        if (files.isEmpty()) {
            log("[!] Tidak ada file JSON di folder data/")
            return
        }

        log("=== Mulai Translate | ${files.size} file | Model ${MODELS[modelIndex]} ===")
        log("Rasio: Widescreen ($lebarWajah / $lebarPolos)")
        var fileKe = 0
        for (file in files) {
            if (stopFlag) break
            fileKe++
            val name = file.name ?: continue
            setProgress(fileKe, files.size, "File: $name")
            if (hasilFolder.findFile(name) != null) {
                log("[LEWATI] $name (sudah ada di hasil)")
                continue
            }

            val checkpoint = ckptFolder.findFile(name)
            // Indeks hanya sah jika file checkpoint pasangannya masih ada.
            // Ini mencegah state lama melewati teks saat checkpoint sudah terhapus.
            val stateFile = if (checkpoint != null) ckptFolder.findFile("$name.state") else null
            val inputFile = checkpoint ?: file
            if (inputFile.length() > 32_000_000L) {
                log("[!] Lewati $name (JSON/checkpoint lebih dari 32 MB; file asli tidak diubah)")
                continue
            }
            val jsonText = bacaFile(inputFile)
            if (jsonText.isNullOrBlank()) {
                log("[!] Gagal membaca $name")
                continue
            }
            if (!kedalamanJsonAman(jsonText, 128)) {
                log("[!] Lewati $name: struktur JSON melebihi 128 tingkat atau tidak seimbang.")
                continue
            }
            val data = try { JsonParser.parseString(jsonText) }
            catch (e: Exception) {
                log("[!] Gagal parse $name: ${e.message}")
                continue
            }

            val targets = kumpulkanSemuaTarget(name, data)
            val gagalManual = mutableListOf<String>()
            if (targets.isEmpty()) {
                writeJsonToHasil(hasilFolder, name, data)
                checkpoint?.delete()
                stateFile?.delete()
                continue
            }

            val prefs = getSharedPreferences("translation_checkpoint", MODE_PRIVATE)
            val prefKey = "idx_" + (projectUri?.toString().orEmpty() + "|" + name).hashCode().toUInt().toString(16)
            val stateText = stateFile?.let { bacaFile(it)?.trim() }
            // File .state di folder proyek bertahan setelah uninstall dan menjadi sumber indeks utama.
            // SharedPreferences hanya cadangan untuk checkpoint lama yang belum memiliki .state.
            // Jika checkpoint hilang, data yang dimuat adalah file asli: wajib mulai dari 0.
            val savedIndex = if (checkpoint != null) {
                // Jika .state ada, hanya indeks valid dari file itu yang boleh dipakai.
                // File .state rusak/tidak terbaca berarti posisi tidak pasti: mulai dari 0
                // agar tidak memakai indeks SharedPreferences lama yang mungkin tidak cocok.
                if (stateFile != null) {
                    stateText?.toIntOrNull() ?: run {
                        log("[CHECKPOINT] $name: file .state ada tetapi tidak valid/tidak terbaca; mulai dari 0 agar tidak ada teks terlewati.")
                        0
                    }
                } else if (prefs.contains(prefKey)) {
                    // Cadangan untuk checkpoint lama pada instalasi yang sama.
                    prefs.getInt(prefKey, 0)
                } else {
                    // Migrasi checkpoint APK lama: versi sebelumnya belum membuat .state.
                    // Estimasi hanya prefix yang terbukti berubah dibanding JSON asli.
                    // Jika ada teks sama/tidak berubah, berhenti di sana agar tidak melewati teks.
                    try {
                            val originalText = bacaFile(file)
                            val originalData = originalText?.let { JsonParser.parseString(it) }
                            val originalTargets = originalData?.let { kumpulkanSemuaTarget(name, it) }
                            if (originalTargets != null && originalTargets.size == targets.size) {
                                val recovered = originalTargets.zip(targets)
                                    .takeWhile { (original, saved) -> original.teks != saved.teks }
                                    .size
                                if (recovered > 0) {
                                    log("[CHECKPOINT] $name: indeks lama dipulihkan secara aman dari isi JSON ($recovered/${targets.size}).")
                                } else {
                                    log("[CHECKPOINT] $name: checkpoint lama tidak memiliki .state; posisi tidak dapat dipastikan, mulai dari 0 agar teks tidak terlewati.")
                                }
                                recovered
                            } else {
                                log("[CHECKPOINT] $name: struktur checkpoint lama tidak cocok dengan file asli; mulai dari 0.")
                                0
                            }
                        } catch (e: Exception) {
                            log("[CHECKPOINT] $name: gagal membaca checkpoint lama (${e.message}); mulai dari 0.")
                            0
                        }
                    }
            } else {
                if (prefs.contains(prefKey)) prefs.edit().remove(prefKey).commit()
                null
            }
            val validIndex = savedIndex != null && savedIndex in 0..targets.size
            if (checkpoint != null && savedIndex != null && !validIndex) {
                log("[CHECKPOINT] Indeks $name tidak valid; mulai ulang dari teks pertama agar tidak ada teks yang terlewati.")
            }
            var idx = if (validIndex) savedIndex!! else 0
            log("[PROSES] $name | ${targets.size} teks | lanjut dari $idx")
            while (idx < targets.size) {
                if (stopFlag) break
                val end = min(idx + UKURAN_BATCH, targets.size)
                val batch = targets.subList(idx, end)
                val translated = translateBatch(batch.map { it.teks to it.lebar }, gagalManual)
                batch.zip(translated).forEach { (target, result) ->
                    target.apply(result)
                }
                if (gagalManual.isNotEmpty()) {
                    if (!catatManualGagal(name, gagalManual)) {
                        throw IllegalStateException("Daftar teks gagal untuk $name tidak dapat disimpan ke manual.txt. Checkpoint dipertahankan; periksa ruang dan izin penyimpanan lalu coba lagi.")
                    }
                    gagalManual.clear()
                }
                konteks.addAll(translated.filter { it.isNotBlank() })
                while (konteks.size > JUMLAH_KONTEKS) konteks.removeAt(0)
                idx = end

                // Simpan data dan indeks setiap batch agar aman jika aplikasi ditutup.
                // JSON checkpoint dan file .state berada di folder proyek (SAF);
                // SharedPreferences hanya menjadi salinan cadangan indeks.
                writeJsonToHasil(ckptFolder, name, data)
                // Simpan indeks ke folder proyek agar dapat dipulihkan setelah update
                // maupun uninstall-install. SharedPreferences tetap disimpan sebagai cadangan.
                if (!tulisTeksCheckpointAman(ckptFolder, "$name.state", idx.toString())) {
                    throw IllegalStateException("Indeks checkpoint $name gagal disimpan ke temp_checkpoint pada teks $idx. Checkpoint JSON dipertahankan; proses dihentikan agar posisi tidak hilang.")
                }
                if (!prefs.edit().putInt(prefKey, idx).commit()) {
                    throw IllegalStateException("Indeks checkpoint $name gagal disimpan ke penyimpanan internal aplikasi pada teks $idx.")
                }
                log("[CHECKPOINT] $name tersimpan pada teks $idx (file .state + cadangan internal).")
                setProgress(idx, targets.size, "$name • $idx/${targets.size}")
            }

            if (stopFlag) {
                log("[CHECKPOINT] $name tersimpan di temp_checkpoint pada teks $idx/${targets.size}")
                break
            }
            writeJsonToHasil(hasilFolder, name, data)
            ckptFolder.findFile(name)?.delete()
            ckptFolder.findFile("$name.state")?.delete()
            prefs.edit().remove(prefKey).commit()
            log("[SELESAI] $name")
        }

        if (stopFlag) {
            log("=== Proses dihentikan. Jalankan lagi untuk melanjutkan dari checkpoint. ===")
        } else {
            log("=== SEMUA PROSES SELESAI ===")
            withContext(Dispatchers.Main) {
                showTaskPopup("Semua tugas selesai", "Seluruh proses translate telah selesai. Periksa folder hasil untuk melihat file terjemahan.")
            }
        }
    }

    private fun writeJsonToHasil(folder: DocumentFile, name: String, data: JsonElement) {
        val bytes = gson.toJson(data).toByteArray(Charsets.UTF_8)
        if (bytes.size > 32 * 1024 * 1024) {
            throw IllegalStateException("Hasil JSON $name melebihi batas aman 32 MB; file lama tidak diubah.")
        }
        val existing = folder.findFile(name)
        val suffix = System.currentTimeMillis().toString() + "_" + (0..9999).random().toString()
        val tempName = "$name.tmp_$suffix"
        val backupName = "$name.bak_$suffix"
        val temp = folder.createFile("application/octet-stream", tempName)
            ?: throw IllegalStateException("Tidak dapat membuat file sementara untuk $name.")
        var backup: DocumentFile? = null
        try {
            contentResolver.openOutputStream(temp.uri, "wt")?.use { it.write(bytes) }
                ?: throw IllegalStateException("Tidak dapat menulis file sementara $name.")
            val stagedFile = folder.findFile(tempName)
                ?: throw IllegalStateException("File sementara $name tidak ditemukan untuk verifikasi.")
            val staged = bacaByteTerbatas(stagedFile, 32 * 1024 * 1024)
            if (staged == null || !staged.contentEquals(bytes)) {
                throw IllegalStateException("Verifikasi file sementara gagal: $name.")
            }

            if (existing != null) {
                if (!existing.renameTo(backupName)) {
                    throw IllegalStateException("Tidak dapat mengamankan file lama $name; file lama tetap dipertahankan.")
                }
                backup = folder.findFile(backupName)
                    ?: throw IllegalStateException("File lama $name sudah diamankan tetapi backup tidak ditemukan.")
            }

            if (!temp.renameTo(name)) {
                backup?.renameTo(name)
                throw IllegalStateException("Tidak dapat memasang file JSON baru $name.")
            }
            val installed = folder.findFile(name)
                ?: throw IllegalStateException("File JSON hasil tidak ditemukan setelah pemasangan: $name.")
            val verified = bacaByteTerbatas(installed, 32 * 1024 * 1024)
            if (verified == null || !verified.contentEquals(bytes)) {
                installed.delete()
                if (backup != null && !backup.renameTo(name)) {
                    throw IllegalStateException("Verifikasi $name gagal dan pemulihan backup juga gagal.")
                }
                throw IllegalStateException("Verifikasi hasil JSON gagal: $name; file lama dipulihkan bila tersedia.")
            }
            backup?.delete()
        } catch (e: Exception) {
            if (folder.findFile(name) == null && backup != null) {
                backup.renameTo(name)
            }
            throw e
        } finally {
            folder.findFile(tempName)?.delete()
        }
    }

    private fun tulisTeksCheckpointAman(folder: DocumentFile, name: String, value: String): Boolean {
        // Indeks checkpoint hanya berupa angka. Hindari rename/move SAF yang
        // tidak didukung oleh sebagian penyedia dokumen Android.
        val existing = folder.findFile(name)
        val target = existing ?: try {
            folder.createFile("text/plain", name)
        } catch (e: Exception) {
            log("[CHECKPOINT] Tidak dapat membuat $name: ${e.message ?: e.javaClass.simpleName}")
            null
        } ?: run {
            log("[CHECKPOINT] Provider penyimpanan tidak dapat membuat file $name.")
            return false
        }

        val previous = if (existing != null) bacaFile(existing) else null
        val bytes = value.toByteArray(Charsets.UTF_8)
        return try {
            val output = contentResolver.openOutputStream(target.uri, "wt")
            if (output == null) {
                log("[CHECKPOINT] OutputStream untuk $name bernilai null.")
                return false
            }
            output.use { stream ->
                stream.write(bytes)
                stream.flush()
            }
            val installed = folder.findFile(name) ?: target
            val actual = bacaFile(installed)
            if (actual == value) {
                log("[CHECKPOINT] Indeks $name tersimpan dan terverifikasi: $value.")
                true
            } else {
                log("[CHECKPOINT] Verifikasi $name tidak cocok. Diharapkan '$value', terbaca '${actual ?: "TIDAK TERBACA"}'.")
                if (previous != null) {
                    try {
                        contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(previous.toByteArray(Charsets.UTF_8)); it.flush() }
                    } catch (restore: Exception) {
                        log("[CHECKPOINT] Pemulihan indeks lama gagal: ${restore.message ?: restore.javaClass.simpleName}")
                    }
                }
                false
            }
        } catch (e: Exception) {
            log("[CHECKPOINT] Gagal menulis $name secara langsung: ${e.message ?: e.javaClass.simpleName}")
            if (previous != null) {
                try {
                    contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(previous.toByteArray(Charsets.UTF_8)); it.flush() }
                } catch (restore: Exception) {
                    log("[CHECKPOINT] Pemulihan indeks lama gagal: ${restore.message ?: restore.javaClass.simpleName}")
                }
            }
            false
        }
    }

    // ===================== RAPIKAN =====================
    private fun mulaiRapikan() {
        if (isRunning || projectUri == null) return
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                val hasilFolder = findOrCreateFolder("hasil") ?: return@withContext
                val files = hasilFolder.listFiles()
                    ?.filter { it.isFile && it.name?.endsWith(".json") == true }
                    ?: emptyList()

                log("=== Rapikan Baris (${files.size} file) ===")
                var total = 0
                files.forEachIndexed { i, file ->
                    setProgress(i + 1, files.size, file.name ?: "")
                    val name = file.name ?: return@forEachIndexed
                    if (file.length() > 32_000_000L) {
                        log("[RAPI] Lewati $name (lebih dari 32 MB)")
                        return@forEachIndexed
                    }
                    try {
                        val jsonText = bacaFile(file) ?: return@forEachIndexed
                        if (!kedalamanJsonAman(jsonText, 128)) {
                            log("[RAPI] Lewati $name: struktur JSON melebihi 128 tingkat atau tidak seimbang.")
                            return@forEachIndexed
                        }
                        val data = JsonParser.parseString(jsonText)
                        val targets = kumpulkanSemuaTarget(name, data)
                        var diubah = 0
                        targets.forEach { t ->
                            if (t.lebar != null) {
                                t.apply(t.teks) // re-apply dengan wrapping baru
                                diubah++
                            }
                        }
                        if (diubah > 0) {
                            writeJsonToHasil(hasilFolder, name, data)
                            total += diubah
                            log("[RAPI] $name: $diubah blok")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("[RAPI] Gagal memproses $name: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
                log("=== Selesai rapikan. Total $total blok ===")
                }
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    // ===================== PASANG MANUAL =====================
    private fun mulaiPasangManual() {
        if (isRunning || projectUri == null) return
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                val manualContent = readTextFile("manual.txt").orEmpty()
                if (manualContent.isBlank()) {
                    log("[!] manual.txt kosong / tidak ada")
                    return@withContext
                }

                // Parse manual.txt sederhana
                val entries = mutableMapOf<String, MutableMap<String, String>>() // filename -> (asli -> arti)
                var currentFile: String? = null
                var currentAsli: String? = null

                manualContent.lines().forEach { line ->
                    when {
                        line.startsWith("### ") && "|" in line -> {
                            currentFile = line.substringAfter("|").trim()
                            currentAsli = null
                        }
                        line.startsWith("ASLI:") -> {
                            currentAsli = line.removePrefix("ASLI:").trim()
                        }
                        line.startsWith("ARTI:") && currentFile != null && currentAsli != null -> {
                            val arti = line.removePrefix("ARTI:").trim()
                            if (arti.isNotEmpty()) {
                                entries.getOrPut(currentFile!!) { mutableMapOf() }[currentAsli!!] = arti
                            }
                            currentAsli = null
                        }
                    }
                }

                val hasilFolder = findOrCreateFolder("hasil") ?: return@withContext
                var totalPasang = 0

                entries.forEach { (filename, map) ->
                    try {
                        val file = hasilFolder.findFile(filename) ?: return@forEach
                        if (file.length() > 32L * 1024L * 1024L) {
                            log("[MANUAL] Lewati $filename: ukuran melebihi 32 MB.")
                            return@forEach
                        }
                        val jsonText = bacaFile(file)
                            ?: throw IllegalStateException("File hasil tidak dapat dibaca.")
                        if (!kedalamanJsonAman(jsonText, 128)) {
                            throw IllegalStateException("Struktur JSON melebihi 128 tingkat atau tidak seimbang.")
                        }
                        val data = JsonParser.parseString(jsonText)
                        val targets = kumpulkanSemuaTarget(filename, data)
                        var pasang = 0
                        targets.forEach { t ->
                            val kunci = t.teks.split(Regex("\\s+")).joinToString(" ")
                            val arti = map[kunci]
                            if (arti != null) {
                                val final = if (t.lebar != null) bungkusBarisPintar(arti, t.lebar) else arti
                                t.apply(final)
                                pasang++
                            }
                        }
                        if (pasang > 0) {
                            writeJsonToHasil(hasilFolder, filename, data)
                            totalPasang += pasang
                            log("[MANUAL] $filename: $pasang baris terpasang")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("[MANUAL ERROR] $filename dilewati: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
                log("=== Pasang Manual selesai. Total $totalPasang baris ===")
                }
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }


    // ===================== SCAN, EKSTRAK JS, DAN CARI TEKS =====================
    private fun semuaFile(
        folder: DocumentFile,
        output: MutableList<DocumentFile>,
        depth: Int = 0
    ) {
        if (depth >= 24 || output.size >= 12000) return
        val folderDilewati = setOf(
            ".git", "node_modules", "cache", "temp_checkpoint",
            "hasil", "hasil_csv", "backup", "backup_7z", "build"
        )
        try {
            folder.listFiles()?.forEach { file ->
                if (output.size >= 12000) return
                try {
                    if (file.isDirectory) {
                        val nama = file.name?.lowercase()
                        if (nama != null && nama !in folderDilewati) {
                            semuaFile(file, output, depth + 1)
                        }
                    } else if (file.isFile) {
                        output.add(file)
                    }
                } catch (e: Exception) {
                    log("[SCAN] Lewati item tidak dapat diakses: ${file.name}")
                }
            }
        } catch (e: Exception) {
            log("[SCAN] Gagal membuka folder: ${folder.name} - ${e.message}")
        }
    }

    // Pembacaan khusus pencarian: batasi byte aktual agar metadata SAF yang keliru
    // tidak membuat readBytes() menghabiskan memori pada file yang sangat besar.
    private fun bacaFilePencarian(file: DocumentFile): String? {
        val batas = 4_000_000
        return try {
            if (file.length() > batas.toLong()) return null
            val input = contentResolver.openInputStream(file.uri) ?: return null
            val output = java.io.ByteArrayOutputStream()
            input.use { stream ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val dibaca = stream.read(buffer)
                    if (dibaca < 0) break
                    total += dibaca
                    if (total > batas) return null
                    output.write(buffer, 0, dibaca)
                }
            }
            String(output.toByteArray(), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun bacaFile(file: DocumentFile, logErrors: Boolean = true): String? {
        return try {
            if (file.length() > 32L * 1024L * 1024L) {
                if (logErrors) log("[!] ${file.name} terlalu besar untuk dibaca (maksimal 32 MB).")
                return null
            }
            val bytes = bacaByteTerbatas(file, 32 * 1024 * 1024) ?: run {
                if (logErrors) log("[!] ${file.name} tidak terbaca atau melebihi batas 32 MB.")
                return null
            }
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            if (logErrors) log("[!] Gagal membaca ${file.name}: ${e.message}")
            null
        }
    }

    private fun simpanLaporan(nama: String, isi: String) {
        val root = getProjectRoot()
        if (root == null) {
            log("[SIMPAN ERROR] Folder proyek tidak tersedia: $nama")
            return
        }
        if (writeTextFile(root, nama, isi)) {
            log("[SIMPAN] $nama berhasil ditulis dan diverifikasi.")
        } else {
            log("[SIMPAN ERROR] $nama gagal ditulis atau diverifikasi.")
        }
    }

    private fun mulaiScanSisa() {
        if (isRunning || projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        stopFlag = false
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: return@withContext
                    val files = mutableListOf<DocumentFile>()
                    semuaFile(root, files)
                    val hasil = mutableListOf<String>()
                    val scenarioKey = getScenarioKey(files)
                    val polaInggris = Regex(
                        "\\b(the|you|your|and|is|are|was|what|where|why|how|he|she|his|her|it's|i'm|my|we|they|not|don't|can't|of|this|that|here|there|with|have|has|will|let's|good|please|thank|thanks|open|night|morning)\\b",
                        RegexOption.IGNORE_CASE
                    )
                    val dataFiles = files.filter {
                        it.name?.endsWith(".json", true) == true &&
                            it.parentFile?.name.equals("data", ignoreCase = true)
                    }
                    val scenarioFiles = files.filter { file ->
                        if (file.name?.endsWith(".sl", true) != true) false
                        else {
                            var parent = file.parentFile
                            var inside = false
                            while (parent != null) {
                                if (parent.name.equals("scenario", ignoreCase = true)) {
                                    inside = true
                                    break
                                }
                                parent = parent.parentFile
                            }
                            inside
                        }
                    }
                    val pluginFiles = files.filter {
                        it.name?.endsWith(".js", true) == true &&
                            it.parentFile?.name.equals("plugins", ignoreCase = true) &&
                            it.parentFile?.parentFile?.name.equals("js", ignoreCase = true)
                    }

                    fun cek(teks: String, sumber: String, lokasi: String) {
                        val cleaned = POLA_KODE_RPGM.replace(teks, " ")
                        if (polaInggris.containsMatchIn(cleaned) && hasil.size < 20000) {
                            hasil.add("$sumber | $lokasi | ${teks.trim().replace(Regex("\\s+"), " ").take(150)}")
                        }
                    }

                    fun scanJson(element: JsonElement, path: String, source: String, depth: Int = 0, visited: IntArray = intArrayOf(0)) {
                        if (depth > 128) throw IllegalStateException("JSON scan terlalu dalam (maksimal 128 tingkat).")
                        visited[0]++
                        if (visited[0] > 250_000) throw IllegalStateException("JSON scan memiliki terlalu banyak elemen (maksimal 250.000).")
                        when {
                            element.isJsonObject -> {
                                val obj = element.asJsonObject
                                val audio = obj.has("volume") && obj.has("pitch")
                                obj.entrySet().forEach { entry ->
                                    if (!(audio && entry.key == "name")) {
                                        scanJson(entry.value, if (path.isEmpty()) entry.key else "$path.${entry.key}", source, depth + 1, visited)
                                    }
                                }
                            }
                            element.isJsonArray -> {
                                var bantuan = false
                                element.asJsonArray.forEachIndexed { index, value ->
                                    val code = if (value.isJsonObject) {
                                        value.asJsonObject.get("code")?.let {
                                            try { it.asInt } catch (_: Exception) { null }
                                        }
                                    } else null
                                    if (code == 108) {
                                        val params = value.asJsonObject.getAsJsonArray("parameters")
                                        val firstParam = params?.firstOrNull()
                                        bantuan = firstParam != null &&
                                            firstParam.isJsonPrimitive &&
                                            firstParam.asJsonPrimitive.isString &&
                                            firstParam.asString == "選択肢ヘルプ"
                                    } else if (code != 408) {
                                        bantuan = false
                                    }
                                    if (code == 108 || code == 111 || code == 402 || (code == 408 && !bantuan)) {
                                        return@forEachIndexed
                                    }
                                    scanJson(value, "$path[$index]", source, depth + 1, visited)
                                }
                            }
                            element.isJsonPrimitive && element.asJsonPrimitive.isString -> {
                                val value = element.asString
                                val missions = polaMisiAndroid.findAll(value).toList()
                                if (missions.isNotEmpty()) {
                                    missions.forEach { match ->
                                        val text = Regex("""\\(.)""").replace(match.groupValues[3]) { it.groupValues[1] }
                                        cek(text, source, "$path (misi)")
                                    }
                                } else if (" " in value && !Regex("""\$|this\.|\);|\.png|\.ogg""").containsMatchIn(value)) {
                                    cek(value, source, path)
                                }
                            }
                        }
                    }

                    val totalTargets = dataFiles.size + scenarioFiles.size + pluginFiles.size
                    var processed = 0
                    for (file in dataFiles) {
                        if (stopFlag) break
                        val name = file.name ?: continue
                        if (file.length() > 4_000_000L) {
                            log("[SCAN] Lewati $name (lebih dari 4 MB)")
                            continue
                        }
                        val content = bacaFile(file) ?: continue
                        try {
                            val jsonContent = content.removePrefix("\uFEFF")
                            if (!kedalamanJsonAman(jsonContent, 128)) {
                                log("[SCAN] Lewati $name: struktur JSON tidak seimbang atau melebihi 128 tingkat.")
                            } else {
                                scanJson(JsonParser.parseString(jsonContent), "", name)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log("[SCAN] JSON tidak valid/tidak terbaca: $name (${e.message ?: e.javaClass.simpleName})")
                        }
                        processed++
                        setProgress(processed, totalTargets, "Scan JSON: $name")
                    }

                    if (scenarioFiles.isNotEmpty() && scenarioKey == null) {
                        log("[SCAN] TS_Decode tidak ditemukan; ${scenarioFiles.size} naskah .sl dilewati.")
                    }
                    for (file in scenarioFiles) {
                        if (stopFlag) break
                        val name = file.name ?: continue
                        if (scenarioKey == null) continue
                        if (file.length() > 4_000_000L) {
                            log("[SCAN] Lewati $name (lebih dari 4 MB)")
                            continue
                        }
                        val raw = bacaFile(file) ?: continue
                        val decoded = xorNaskah(raw, scenarioKey)
                        decoded.lineSequence().forEachIndexed { lineIndex, line ->
                            extractNaskahParts(line).forEach { part ->
                                cek(part.text, name, "baris ${lineIndex + 1}")
                            }
                        }
                        processed++
                        setProgress(processed, totalTargets, "Scan naskah: $name")
                    }

                    val literal = Regex("""(["'])(.*?)(?<!\\)\1""")
                    for (file in pluginFiles) {
                        if (stopFlag) break
                        val name = file.name ?: continue
                        if (file.length() > 4_000_000L) {
                            log("[SCAN] Lewati $name (lebih dari 4 MB)")
                            continue
                        }
                        val content = bacaFile(file) ?: continue
                        content.lineSequence().forEachIndexed { lineIndex, line ->
                            val trimmed = line.trimStart()
                            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                                return@forEachIndexed
                            }
                            literal.findAll(line).forEach { match ->
                                val value = match.groupValues[2]
                                if (" " in value.trim()) cek(value, name, "baris ${lineIndex + 1}")
                            }
                        }
                        processed++
                        setProgress(processed, totalTargets, "Scan plugin: $name")
                    }

                    val status = if (stopFlag) "Dihentikan pengguna" else "Selesai"
                    val report = "=== LAPORAN SCAN TEKS BERPOTENSI INGGRIS ===\nStatus: $status\nJumlah file diperiksa: $processed / $totalTargets\nJumlah kandidat: ${hasil.size}\n\n" + hasil.joinToString("\n")
                    simpanLaporan("laporan_scan_android.txt", report)
                    log("[SCAN] $status. ${hasil.size} baris kandidat.")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Scan $status: ${hasil.size} temuan", Toast.LENGTH_LONG).show()
                        showTaskPopup("Scan $status", "Jumlah file diperiksa: $processed / $totalTargets\nJumlah kandidat teks: ${hasil.size}. Laporan: laporan_scan_android.txt")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("[SCAN ERROR] ${e.message ?: e.javaClass.simpleName}")
                showTaskPopup("Scan mengalami error", e.message ?: e.javaClass.simpleName)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    private fun mulaiEkstrakPluginJs() {
        if (isRunning || projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        stopFlag = false
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: return@withContext
                    val files = mutableListOf<DocumentFile>()
                    semuaFile(root, files)
                    val output = mutableListOf<String>()
                    val literal = Regex("""(["'])(.*?)(?<!\\)\1""")
                    var stringIndex = 0
                    // Ekstraksi dan impor harus memakai file plugin yang sama agar nomor TX_ tidak bergeser.
                    val plugin = files.firstOrNull { it.name == "CNTL_TranslationOverride.js" }
                    if (plugin == null) {
                        log("[JS] CNTL_TranslationOverride.js tidak ditemukan.")
                        return@withContext
                    }
                    if (plugin.length() > 4_000_000L) {
                        throw IllegalStateException("File plugin terlalu besar (maksimal 4 MB) untuk ekstraksi aman.")
                    }
                    val source = bacaFile(plugin) ?: throw IllegalStateException("Plugin tidak dapat dibaca.")
                    source.lineSequence().forEachIndexed { _, line ->
                        val trimmed = line.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) return@forEachIndexed
                        literal.findAll(line).forEach { match ->
                            val index = stringIndex++
                            val value = match.groupValues[2].trim()
                            if (value.length >= 3 && Regex("[A-Za-z]{2}").containsMatchIn(value) &&
                                value !in setOf("use strict", "true", "false", "undefined", "function", "return", "this", "null", "NaN") &&
                                !value.startsWith("img/") && !value.startsWith("audio/")) {
                                output.add("TX_${index.toString().padStart(4, '0')} ||| $value")
                            }
                        }
                    }
                    simpanLaporan("teks_plugin.txt", output.joinToString("\n"))
                    log("[JS] Ekstraksi selesai dari ${plugin.name}: ${output.size} teks ditemukan.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[JS EXTRACT ERROR] $detail")
                showTaskPopup("Ekstraksi teks plugin gagal", detail)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    private data class HasilCariTeks(val file: DocumentFile, val path: String, val baris: Int, val cuplikan: String)

    private fun jalurRelatifProyek(file: DocumentFile, root: DocumentFile): String {
        val bagian = mutableListOf<String>()
        var current: DocumentFile? = file
        var langkah = 0
        while (current != null && langkah++ < 64) {
            if (current.uri == root.uri) return bagian.asReversed().joinToString("/")
            bagian.add(current.name ?: "(nama tidak diketahui)")
            current = current.parentFile
        }
        return bagian.asReversed().joinToString("/")
    }

    private fun tampilkanHasilCari(hasil: List<HasilCariTeks>) {
        if (hasil.isEmpty()) return
        val labels = hasil.map { "\${it.path} • baris \${it.baris}\n\${it.cuplikan}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Hasil pencarian (\${hasil.size})")
            .setItems(labels) { _, which ->
                val item = hasil[which]
                AlertDialog.Builder(this)
                    .setTitle("Lokasi teks ditemukan")
                    .setMessage("File: \${item.path}\nBaris: \${item.baris}\n\n\${item.cuplikan}")
                    .setNegativeButton("Tutup", null)
                    .setPositiveButton("Buka file") { _, _ ->
                        try {
                            val mime = when (item.file.name?.substringAfterLast('.', "")?.lowercase()) {
                                "json" -> "application/json"
                                "js" -> "text/javascript"
                                "csv" -> "text/csv"
                                "html" -> "text/html"
                                else -> "text/plain"
                            }
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(item.file.uri, mime)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(intent, "Buka file dengan"))
                        } catch (e: Exception) {
                            Toast.makeText(this, "Tidak ada aplikasi yang dapat membuka file ini: \${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                    .show()
            }
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun dialogCariTeks() {
        if (projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply { hint = "Masukkan teks yang dicari" }
        AlertDialog.Builder(this)
            .setTitle("Cari teks di proyek")
            .setView(input)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Cari") { _, _ ->
                val query = input.text.toString().trim()
                if (query.isNotEmpty()) jalankanCariTeks(query)
            }
            .show()
    }

    private fun jalankanCariTeks(query: String) {
        if (isRunning) {
            Toast.makeText(this, "Proses lain masih berjalan", Toast.LENGTH_SHORT).show()
            return
        }
        if (query.isBlank()) return

        stopFlag = false
        isRunning = true
        startTranslationKeepAlive()
        progressBar.progress = 0
        statusText.text = "Menyiapkan pencarian..."
        log("[CARI] Mulai mencari: $query")

        scope.launch {
            try {
                val hasilPencarian = withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: throw IllegalStateException("Folder proyek tidak tersedia")
                    val files = mutableListOf<DocumentFile>()
                    daftarFilePencarian(root, files, 0)
                    val daftarMungkinTerbatas = files.size >= 15000
                    if (daftarMungkinTerbatas) {
                        log("[CARI] Batas aman 15.000 file tercapai; sebagian file mungkin tidak masuk pencarian.")
                    }
                    val hasil = mutableListOf<HasilCariTeks>()
                    val contohLewati = mutableListOf<String>()
                    val contohError = mutableListOf<String>()
                    var jumlahLewati = 0
                    var jumlahError = 0
                    val scenarioKey = getScenarioKey(files)

                    files.forEachIndexed { index, file ->
                        currentCoroutineContext().ensureActive()
                        if (stopFlag) return@forEachIndexed
                        val name = file.name ?: return@forEachIndexed
                        try {
                            if (file.length() > 4_000_000L) {
                                jumlahLewati++
                                if (contohLewati.size < 5) contohLewati.add("$name (>4 MB)")
                                return@forEachIndexed
                            }
                            val raw = bacaFilePencarian(file) ?: run {
                                jumlahLewati++
                                if (contohLewati.size < 5) contohLewati.add("$name (tidak terbaca atau ukuran aktual melebihi 4 MB)")
                                return@forEachIndexed
                            }
                            val content = if (name.endsWith(".sl", true)) {
                                if (scenarioKey == null) {
                                    jumlahLewati++
                                    if (contohLewati.size < 5) contohLewati.add("$name (kunci naskah tidak ditemukan)")
                                    return@forEachIndexed
                                }
                                xorNaskah(raw, scenarioKey)
                            } else raw

                            for ((lineIndex, line) in content.lineSequence().withIndex()) {
                                currentCoroutineContext().ensureActive()
                                if (stopFlag) break
                                if (line.contains(query, ignoreCase = true) && hasil.size < 5000) {
                                    hasil.add(HasilCariTeks(file, jalurRelatifProyek(file, root), lineIndex + 1, line.trim().replace(Regex("\\s+"), " ").take(200)))
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            jumlahError++
                            if (contohError.size < 5) {
                                contohError.add("$name: ${e.message ?: e.javaClass.simpleName}")
                            }
                        }
                        // Hindari membanjiri main thread dengan ribuan pembaruan progress.
                        if (index % 20 == 0 || index == files.lastIndex) {
                            withContext(Dispatchers.Main) {
                                setProgress(index + 1, files.size, "Mencari: $name (${index + 1}/${files.size})")
                            }
                        }
                    }

                    val status = if (stopFlag) "Pencarian dihentikan" else "Pencarian selesai"
                    val ringkasanLewati = if (jumlahLewati > 0) {
                        "\nFile dilewati: $jumlahLewati\n" + contohLewati.joinToString("\n")
                    } else ""
                    val ringkasanError = if (jumlahError > 0) {
                        "\nGagal dibaca: $jumlahError\n" + contohError.joinToString("\n")
                    } else ""
                    val infoBatas = if (daftarMungkinTerbatas) "\nPERINGATAN: Batas 15.000 file tercapai; hasil mungkin belum mencakup seluruh proyek." else ""
                    val infoHasil = if (hasil.size >= 5000) "\nPERINGATAN: Hasil dibatasi maksimal 5.000 temuan." else ""
                    val laporan = "Kata kunci: $query\nStatus: $status\nJumlah file: ${files.size}\nJumlah temuan: ${hasil.size}" +
                        infoBatas + infoHasil + ringkasanLewati + ringkasanError + "\n\n" +
                        hasil.joinToString("\n") { "\${it.path} | baris \${it.baris} | \${it.cuplikan}" }

                    val reportBytes = laporan.toByteArray(Charsets.UTF_8)
                    if (reportBytes.size > 8 * 1024 * 1024) {
                        throw IllegalStateException("Laporan pencarian melebihi batas aman 8 MB; hasil belum ditulis.")
                    }
                    val reportFile = root.findFile("hasil_pencarian.txt")
                        ?: root.createFile("text/plain", "hasil_pencarian.txt")
                    if (reportFile != null) {
                        contentResolver.openOutputStream(reportFile.uri, "wt")?.use {
                            it.write(reportBytes)
                            it.flush()
                        } ?: throw IllegalStateException("Tidak dapat menyimpan laporan pencarian")
                        val savedReport = bacaByteTerbatas(reportFile, 8 * 1024 * 1024)?.toString(Charsets.UTF_8)
                        if (savedReport != laporan) {
                            throw IllegalStateException("Verifikasi hasil_pencarian.txt gagal; laporan belum tersimpan utuh")
                        }
                    } else {
                        throw IllegalStateException("Gagal membuat hasil_pencarian.txt")
                    }
                    hasil.toList() to stopFlag
                }
                val daftarHasil = hasilPencarian.first
                val jumlah = daftarHasil.size
                val dihentikan = hasilPencarian.second
                tampilkanHasilCari(daftarHasil)
                if (dihentikan) {
                    log("[CARI] Dihentikan. $jumlah temuan parsial. hasil_pencarian.txt berhasil disimpan dan diverifikasi.")
                    statusText.text = "Pencarian dihentikan • $jumlah temuan"
                    Toast.makeText(this@MainActivity, "Pencarian dihentikan: $jumlah temuan temuan", Toast.LENGTH_LONG).show()
                } else {
                    log("[CARI] Selesai. $jumlah temuan. hasil_pencarian.txt berhasil disimpan dan diverifikasi.")
                    statusText.text = "Pencarian selesai • $jumlah temuan"
                    Toast.makeText(this@MainActivity, "Pencarian selesai: $jumlah temuan temuan", Toast.LENGTH_LONG).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[CARI ERROR] $detail")
                showTaskPopup("Pencarian teks gagal", detail)
                statusText.text = "Pencarian gagal"
                Toast.makeText(this@MainActivity, "Pencarian gagal: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    // Hanya kumpulkan jenis file yang dicari; hindari folder backup/cache dan rekursi terlalu dalam.
    private suspend fun daftarFilePencarian(
        folder: DocumentFile,
        output: MutableList<DocumentFile>,
        depth: Int
    ) {
        currentCoroutineContext().ensureActive()
        if (stopFlag || depth > 20 || output.size >= 15000) return
        val ekstensi = setOf(".json", ".js", ".csv", ".txt", ".html", ".sl")
        val folderDilewati = setOf("node_modules", ".git", ".gradle", "temp_checkpoint", "temp", "cache", "backup", "backup_7z", "build", "hasil", "hasil_csv", "scenario_ori")
        folder.listFiles()?.forEach { file ->
            currentCoroutineContext().ensureActive()
            if (stopFlag || output.size >= 15000) return
            try {
                if (file.isDirectory) {
                    val namaFolder = file.name?.lowercase()
                    if (namaFolder != null && namaFolder !in folderDilewati) {
                        daftarFilePencarian(file, output, depth + 1)
                    }
                } else if (file.isFile && ekstensi.any { file.name?.endsWith(it, true) == true }) {
                    output.add(file)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("[CARI] Lewati item tidak dapat diakses: ${file.name}")
            }
        }
    }


    private data class NaskahPart(val start: Int, val end: Int, val text: String)
    private data class MissionTarget(val text: String, val apply: (String) -> Unit)
    private val polaMisiAndroid = Regex("""(setNextMission\(\s*)(["'])((?:\\.|(?!\2).)*)\2""")
    private val polaPilihanNaskah = Regex("""(?<= )([^ =]+=)([^ /\r]+)(?=/)""")

    private fun gameFolder(name: String): DocumentFile? {
        val root = getProjectRoot() ?: return null
        return root.findFile("www")?.findFile(name) ?: root.findFile(name)
    }

    private fun getScenarioKey(files: List<DocumentFile>): Int? {
        val config = files.firstOrNull { it.name == "plugins.js" } ?: return null
        if (config.length() > 4_000_000L) {
            log("[NASKAH] plugins.js lebih dari 4 MB; pembacaan kunci dilewati untuk menjaga memori.")
            return null
        }
        val source = bacaFile(config) ?: return null
        val line = source.lineSequence().firstOrNull { it.contains("\"name\":\"TS_Decode\"") } ?: return null
        if (!line.contains("\"Decode\":\"true\"")) return 0
        return Regex("\"Key\":\"(\\d+)\"").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 255
    }

    private fun xorNaskah(source: String, key: Int): String {
        if (key == 0) return source
        return buildString(source.length) { source.forEach { append((it.code xor (key and 255)).toChar()) } }
    }

    private fun extractNaskahParts(line: String): List<NaskahPart> {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.first() in ";*") return emptyList()
        if (trimmed.startsWith("@")) {
            if (!trimmed.startsWith("@select ")) return emptyList()
            return polaPilihanNaskah.findAll(line).mapNotNull { m ->
                val value = m.groupValues[2]
                if (Regex("[A-Za-z]{2}").containsMatchIn(value))
                    NaskahPart(m.groups[2]!!.range.first, m.groups[2]!!.range.last + 1, value.replace("\u3000", " "))
                else null
            }.toList()
        }
        var start = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        val speaker = Regex("""^\[[^\]]*\]\s*""").find(line.substring(start))
        if (speaker != null) start += speaker.value.length
        val value = line.substring(start).trimEnd()
        if (!Regex("[A-Za-z]").containsMatchIn(value)) return emptyList()
        val clean = value.replace("\\n", "\n").replace("#ハート#", "<hati>").replace("＃ハート＃", "<hati>")
        return listOf(NaskahPart(start, start + value.length, clean))
    }

    private fun applyNaskahParts(line: String, parts: List<NaskahPart>, cache: Map<String, String>): String {
        var result = line
        val choice = line.trimStart().startsWith("@")
        parts.asReversed().forEach { part ->
            var value = cache[part.text] ?: return@forEach
            value = value.replace("<hati>", "#ハート#")
            value = if (choice) value.replace("\n", " ").replace(" ", "\u3000").replace("/", "-")
            else value.replace("\r", "").replace("\n", "\\n")
                .let { if (it.startsWith("@") || it.startsWith(";") || it.startsWith("*") || it.startsWith("[")) "… $it" else it }
            result = result.substring(0, part.start) + value + result.substring(part.end)
        }
        return result
    }

    // Baca file backup secara bertahap agar metadata ukuran SAF yang keliru
    // tidak menyebabkan readBytes() menghabiskan RAM sebelum batas diperiksa.
    private fun bacaByteTerbatas(file: DocumentFile, batas: Int): ByteArray? {
        if (batas < 0 || file.length() > batas.toLong()) return null
        return try {
            contentResolver.openInputStream(file.uri)?.use { input ->
                val output = java.io.ByteArrayOutputStream(min(batas, 8192))
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (total > batas - count) return null
                    output.write(buffer, 0, count)
                    total += count
                }
                output.toByteArray()
            }
        } catch (e: Exception) {
            log("[FILE] Gagal membaca file berbatas: ${e.message}")
            null
        }
    }

    private fun copyTreeSaf(source: DocumentFile, destination: DocumentFile, depth: Int = 0): Boolean {
        if (depth >= 24) {
            log("[NASKAH] Batas kedalaman folder backup tercapai.")
            return false
        }
        return try {
            val children = source.listFiles() ?: return false
            children.all { child ->
                val name = child.name ?: return@all false
                if (child.isDirectory) {
                    val folder = destination.findFile(name)?.takeIf { it.isDirectory }
                        ?: destination.createDirectory(name)
                        ?: return@all false
                    copyTreeSaf(child, folder, depth + 1)
                } else if (child.isFile) {
                    // Hindari menghabiskan RAM saat menyalin satu file skenario yang sangat besar.
                    if (child.length() > 64L * 1024L * 1024L) {
                        log("[NASKAH] File terlalu besar untuk dicadangkan dengan aman: $name")
                        return@all false
                    }
                    val bytes = bacaByteTerbatas(child, 64 * 1024 * 1024)
                        ?: return@all false
                    val existing = destination.findFile(name)
                    val target = existing ?: destination.createFile("application/octet-stream", name)
                        ?: return@all false
                    if (existing != null) {
                        val current = bacaByteTerbatas(target, 64 * 1024 * 1024)
                        current != null && current.contentEquals(bytes)
                    } else {
                        val written = contentResolver.openOutputStream(target.uri, "w")?.use { out ->
                            out.write(bytes)
                            out.flush()
                            true
                        } ?: false
                        val verified = if (written) bacaByteTerbatas(target, 64 * 1024 * 1024) else null
                        written && verified != null && verified.contentEquals(bytes)
                    }
                } else true
            }
        } catch (e: Exception) {
            log("[NASKAH] Gagal menyalin cadangan: ${e.message}")
            false
        }
    }

    private fun saveSisaCache(cache: Map<String, String>): Boolean {
        return tulisTeksRoot("cache_sisa_android.json", gson.toJson(cache))
    }

    private suspend fun translateSisaTexts(texts: List<String>, cache: MutableMap<String, String>) {
        val missing = texts.distinct().filter { it !in cache }
        missing.chunked(UKURAN_BATCH).forEachIndexed { index, batch ->
            if (stopFlag) return@forEachIndexed
            val result = translateBatch(batch.map { it to 9999 })
            batch.zip(result).forEach { (source, translated) ->
                if (translated.isNotBlank() && translated != source) cache[source] = translated
            }
            if (!saveSisaCache(cache)) {
                throw IllegalStateException("Cache teks tersisa gagal disimpan/diverifikasi. Proses dihentikan agar batch tidak hilang.")
            }
            setProgress(min((index + 1) * UKURAN_BATCH, missing.size), missing.size, "Teks tersisa")
        }
    }

    // Verifikasi struktur saja: isi scenario aktif boleh sudah diterjemahkan,
    // sedangkan scenario_ori tetap menyimpan file asli untuk proses ulang.
    private fun verifyTreeStructure(source: DocumentFile, backup: DocumentFile, depth: Int = 0): Boolean {
        if (depth >= 24) return false
        return try {
            val sourceItems = source.listFiles() ?: return false
            sourceItems.all { item ->
                val name = item.name ?: return@all false
                val saved = backup.findFile(name) ?: return@all false
                when {
                    item.isDirectory -> saved.isDirectory && verifyTreeStructure(item, saved, depth + 1)
                    item.isFile -> saved.isFile
                    else -> true
                }
            }
        } catch (e: Exception) {
            log("[NASKAH] Verifikasi struktur backup gagal: ${e.message}")
            false
        }
    }

    private suspend fun translateScenarioTree(
        source: DocumentFile,
        target: DocumentFile,
        key: Int,
        cache: MutableMap<String, String>,
        depth: Int = 0,
        processed: IntArray = intArrayOf(0)
    ) {
        if (depth >= 24) {
            log("[NASKAH] Batas kedalaman folder tercapai.")
            return
        }
        val children = try { source.listFiles() } catch (e: Exception) {
            log("[NASKAH] Gagal membaca folder ${source.name}: ${e.message}")
            null
        } ?: return
        for (file in children) {
            if (stopFlag || processed[0] >= 5000) break
            val name = file.name ?: continue
            try {
                if (file.isDirectory) {
                    val sub = target.findFile(name)?.takeIf { it.isDirectory }
                        ?: target.createDirectory(name)
                    if (sub != null) translateScenarioTree(file, sub, key, cache, depth + 1, processed)
                } else if (file.isFile && name.endsWith(".sl", true)) {
                    if (file.length() > 16L * 1024L * 1024L) {
                        log("[NASKAH] Lewati $name: ukuran melebihi 16 MB.")
                        continue
                    }
                    val bytes = bacaByteTerbatas(file, 16 * 1024 * 1024)
                    if (bytes == null) {
                        log("[NASKAH] Lewati $name: file tidak terbaca atau ukuran aktual melebihi 16 MB.")
                        continue
                    }
                    val decoded = xorNaskah(bytes.toString(Charsets.UTF_8), key)
                    val lines = decoded.split("\n")
                    val parts = lines.map { extractNaskahParts(it) }
                    translateSisaTexts(parts.flatten().map { it.text }, cache)
                    if (stopFlag) break
                    val translated = lines.mapIndexed { i, line -> applyNaskahParts(line, parts[i], cache) }.joinToString("\n")
                    val output = xorNaskah(translated, key).toByteArray(Charsets.UTF_8)
                    if (output.size > 16 * 1024 * 1024) {
                        log("[NASKAH] Lewati $name: hasil terjemahan melebihi batas 16 MB; file asli tidak diubah.")
                        continue
                    }
                    val dest = target.findFile(name) ?: target.createFile("application/octet-stream", name)
                    if (dest == null) {
                        log("[NASKAH] Gagal membuat file tujuan $name; file backup asli tetap aman.")
                        continue
                    }
                    // Tangkap juga exception saat menulis/membaca verifikasi agar file parsial
                    // selalu dicoba dipulihkan dari salinan scenario_ori.
                    val written = try {
                        contentResolver.openOutputStream(dest.uri, "wt")?.use { out ->
                            out.write(output)
                            out.flush()
                            true
                        } ?: false
                    } catch (e: Exception) {
                        log("[NASKAH] Penulisan $name gagal: ${e.message}")
                        false
                    }
                    val verified = if (written) {
                        try { bacaByteTerbatas(dest, 16 * 1024 * 1024) }
                        catch (e: Exception) {
                            log("[NASKAH] Verifikasi $name gagal dibaca: ${e.message}")
                            null
                        }
                    } else null
                    if (verified != null && verified.contentEquals(output)) {
                        processed[0]++
                        log("[NASKAH] $name selesai dan diverifikasi.")
                    } else {
                        // Pulihkan file target dari byte backup sumber bila pemasangan parsial/gagal.
                        val restoredWrite = try {
                            contentResolver.openOutputStream(dest.uri, "wt")?.use { out ->
                                out.write(bytes)
                                out.flush()
                                true
                            } ?: false
                        } catch (e: Exception) {
                            log("[NASKAH] Penulisan pemulihan $name gagal: ${e.message}")
                            false
                        }
                        val restoredBytes = if (restoredWrite) {
                            try { bacaByteTerbatas(dest, 16 * 1024 * 1024) }
                            catch (e: Exception) { null }
                        } else null
                        if (restoredBytes != null && restoredBytes.contentEquals(bytes)) {
                            log("[NASKAH] Hasil $name gagal diverifikasi; file asli berhasil dipulihkan dari scenario_ori.")
                        } else {
                            log("[NASKAH] KRITIS: hasil dan pemulihan $name gagal. Pulihkan manual dari scenario_ori.")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("[NASKAH] Gagal memproses $name: ${e.message}")
            }
        }
        if (processed[0] >= 5000) log("[NASKAH] Batas 5.000 file tercapai.")
    }

    // Periksa kedalaman sebelum Gson mem-parse agar JSON bersarang ekstrem
    // tidak lebih dulu memicu rekursi parser yang terlalu dalam.
    private fun kedalamanJsonAman(raw: String, batas: Int): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in raw) {
            if (inString) {
                if (escaped) {
                    escaped = false
                } else when (ch) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > batas) return false
                }
                '}', ']' -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return !inString && depth == 0
    }

    private fun collectMissionTargets(
        element: JsonElement,
        setter: (JsonElement) -> Unit,
        out: MutableList<MissionTarget>,
        depth: Int = 0,
        visited: IntArray = intArrayOf(0)
    ) {
        if (depth > 128) throw IllegalStateException("Struktur JSON misi terlalu dalam (maksimal 128 tingkat).")
        visited[0]++
        if (visited[0] > 250_000) throw IllegalStateException("JSON misi memiliki terlalu banyak elemen (maksimal 250.000).")
        when {
            element.isJsonObject -> element.asJsonObject.entrySet().forEach { entry ->
                collectMissionTargets(entry.value, { value -> element.asJsonObject.add(entry.key, value) }, out, depth + 1, visited)
            }
            element.isJsonArray -> {
                val array = element.asJsonArray
                for (i in 0 until array.size()) collectMissionTargets(array[i], { value -> array.set(i, value) }, out, depth + 1, visited)
            }
            element.isJsonPrimitive && element.asJsonPrimitive.isString -> {
                val value = element.asString
                if (polaMisiAndroid.containsMatchIn(value)) out.add(MissionTarget(value) { updated -> setter(com.google.gson.JsonPrimitive(updated)) })
            }
        }
    }

    private fun translateMissionValue(source: String, cache: Map<String, String>): String {
        return polaMisiAndroid.replace(source) { m ->
            val original = Regex("""\\(.)""").replace(m.groupValues[3]) { it.groupValues[1] }
            val quote = m.groupValues[2]
            val translated = cache[original] ?: original
            m.groupValues[1] + quote + translated.replace("\\", "\\\\").replace(quote, "\\" + quote).replace("\n", " ") + quote
        }
    }

    private fun mulaiTerjemahTeksTersisa() {
        if (isRunning || projectUri == null) return
        isRunning = true
        startTranslationKeepAlive()
        stopFlag = false
        scope.launch(Dispatchers.IO) {
            try {
                if (apiKeys.isEmpty()) loadKeysAndKamus()
                if (apiKeys.isEmpty()) { log("[!] api_keys.txt belum ada atau kosong"); return@launch }
                val root = getProjectRoot() ?: return@launch
                val all = mutableListOf<DocumentFile>()
                semuaFile(root, all)
                val cache = mutableMapOf<String, String>()
                readTextFile("cache_sisa_android.json")?.let { saved ->
                    try { JsonParser.parseString(saved).asJsonObject.entrySet().forEach { cache[it.key] = it.value.asString } }
                    catch (_: Exception) {}
                }

                // Terjemahkan teks misi yang ditanam dalam string JSON.
                val data = gameFolder("data")
                val jsonFiles = data?.listFiles()?.filter { it.isFile && it.name?.endsWith(".json", true) == true } ?: emptyList()
                var missionCount = 0
                for ((index, file) in jsonFiles.withIndex()) {
                    if (stopFlag) break
                    val name = file.name ?: continue
                    // Periksa metadata sebelum membaca isi JSON agar file besar tidak memenuhi RAM.
                    if (file.length() > 32L * 1024L * 1024L) {
                        log("[MISI] Lewati $name: ukuran melebihi 32 MB.")
                        continue
                    }
                    val originalBytes = bacaByteTerbatas(file, 32 * 1024 * 1024)
                    if (originalBytes == null) {
                        log("[MISI] Lewati $name: file tidak terbaca atau ukuran aktual melebihi 32 MB.")
                        continue
                    }
                    val raw = originalBytes.toString(Charsets.UTF_8)
                    if (!kedalamanJsonAman(raw, 128)) {
                        log("[MISI] Lewati $name: struktur JSON tidak valid atau melebihi 128 tingkat.")
                        continue
                    }
                    val json = try { JsonParser.parseString(raw) } catch (_: Exception) { continue }
                    val targets = mutableListOf<MissionTarget>()
                    collectMissionTargets(json, { _ -> }, targets)
                    val texts = targets.flatMap { target ->
                        polaMisiAndroid.findAll(target.text).map { m ->
                            Regex("""\\(.)""").replace(m.groupValues[3]) { it.groupValues[1] }
                        }.filter { Regex("[A-Za-z]").containsMatchIn(it) }.toList()
                    }
                    translateSisaTexts(texts, cache)
                    // Cache batch yang sudah selesai tetap tersimpan, tetapi jangan menulis file misi
                    // jika pengguna meminta berhenti saat proses penerjemahan berlangsung.
                    if (stopFlag) break
                    if (targets.isNotEmpty()) {
                        val existingBackup = file.parentFile?.findFile(name + ".bak_mission")
                        val backup = existingBackup
                            ?: file.parentFile?.createFile("application/json", name + ".bak_mission")
                            ?: throw IllegalStateException("Gagal membuat backup misi: $name")
                        if (existingBackup == null) {
                            val backupWritten = contentResolver.openOutputStream(backup.uri, "wt")?.use {
                                it.write(originalBytes)
                                it.flush()
                                true
                            } ?: false
                            val backupCheck = if (backupWritten) bacaByteTerbatas(backup, 32 * 1024 * 1024) else null
                            if (backupCheck == null || !backupCheck.contentEquals(originalBytes)) {
                                throw IllegalStateException("Backup misi gagal diverifikasi; file asli tidak diubah: $name")
                            }
                        } else {
                            if (backup.length() <= 0L || backup.length() > 32L * 1024L * 1024L) {
                                throw IllegalStateException("Backup misi lama kosong atau melebihi 32 MB; tidak ditimpa: $name")
                            }
                            val backupCheck = bacaByteTerbatas(backup, 32 * 1024 * 1024)
                            if (backupCheck == null || backupCheck.isEmpty()) {
                                throw IllegalStateException("Backup misi lama tidak dapat diverifikasi; tidak ditimpa: $name")
                            }
                        }
                        targets.forEach { it.apply(translateMissionValue(it.text, cache)) }
                        val updatedBytes = gson.toJson(json).toByteArray(Charsets.UTF_8)
                        if (updatedBytes.size > 32 * 1024 * 1024) {
                            throw IllegalStateException("Hasil JSON melebihi batas 32 MB; file asli tidak diubah: $name")
                        }
                        val writeError = try {
                            val written = contentResolver.openOutputStream(file.uri, "wt")?.use {
                                it.write(updatedBytes)
                                it.flush()
                                true
                            } ?: false
                            if (!written) "Output stream tidak tersedia." else {
                                val verified = bacaByteTerbatas(file, 32 * 1024 * 1024)
                                if (verified == null || !verified.contentEquals(updatedBytes)) {
                                    "Verifikasi hasil tulis tidak cocok."
                                } else null
                            }
                        } catch (e: Exception) {
                            e.message ?: e.javaClass.simpleName
                        }
                        if (writeError != null) {
                            val restored = try {
                                contentResolver.openOutputStream(file.uri, "wt")?.use {
                                    it.write(originalBytes)
                                    it.flush()
                                }
                                bacaByteTerbatas(file, 32 * 1024 * 1024)
                            } catch (restoreError: Exception) {
                                log("[MISI] Pemulihan $name gagal: ${restoreError.message}")
                                null
                            }
                            if (restored != null && restored.contentEquals(originalBytes)) {
                                throw IllegalStateException("$writeError File asli berhasil dipulihkan: $name")
                            } else {
                                throw IllegalStateException("$writeError PEMULIHAN GAGAL. Pulihkan manual dari ${name}.bak_mission")
                            }
                        }
                        missionCount += texts.size
                    }
                    setProgress(index + 1, jsonFiles.size, "Misi")
                }
                log("[MISI] $missionCount teks misi diproses.")

                // Naskah tersandi .sl: hanya ubah jika konfigurasi TS_Decode dikenali.
                val scenario = gameFolder("scenario")?.takeIf { it.isDirectory }
                val slFiles = all.filter { it.name?.endsWith(".sl", true) == true }
                if (scenario != null && slFiles.isNotEmpty()) {
                    val key = getScenarioKey(all)
                    if (key == null) log("[NASKAH] TS_Decode tidak ditemukan; .sl tidak diubah.")
                    else {
                        val scenarioParent = scenario.parentFile ?: root
                        val original = scenarioParent.findFile("scenario_ori")?.takeIf { it.isDirectory }
                            ?: scenarioParent.createDirectory("scenario_ori")
                        if (original == null) {
                            log("[NASKAH] Gagal membuat folder cadangan; file .sl tidak diubah.")
                        } else if (original.listFiles().isNullOrEmpty()) {
                            if (copyTreeSaf(scenario, original) && original.listFiles()?.isNotEmpty() == true) {
                                log("[NASKAH] Backup berhasil dibuat dan diverifikasi: scenario_ori/")
                                translateScenarioTree(original, scenario, key, cache)
                            } else {
                                log("[NASKAH] Backup tidak lengkap/gagal diverifikasi; file .sl tetap aman dan tidak diubah.")
                            }
                        } else if (verifyTreeStructure(scenario, original)) {
                            log("[NASKAH] Struktur scenario_ori/ lengkap; backup asli digunakan untuk proses ulang.")
                            translateScenarioTree(original, scenario, key, cache)
                        } else if (copyTreeSaf(scenario, original) && verifyTreeStructure(scenario, original)) {
                            // Lengkapi backup parsial yang tertinggal dari proses sebelumnya.
                            // copyTreeSaf membandingkan file yang sudah ada dan tidak menimpanya jika berbeda.
                            log("[NASKAH] Backup parsial berhasil dilengkapi dan diverifikasi: scenario_ori/")
                            translateScenarioTree(original, scenario, key, cache)
                        } else {
                            log("[NASKAH] Cadangan scenario_ori/ tidak cocok/tidak lengkap dan tidak dapat dilengkapi dengan aman; file .sl tidak diubah. Periksa backup sebelum mencoba lagi.")
                        }
                    }
                } else log("[NASKAH] Folder www/scenario atau scenario/*.sl tidak ditemukan.")
                log("=== TERJEMAHAN TEKS TERSISA SELESAI ===")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[TEKS SISA ERROR] $detail")
                showTaskPopup("Terjemahan teks tersisa gagal", detail)
            }
            finally { isRunning = false
                stopTranslationKeepAlive() }
        }
    }


    private fun catatManualGagal(filename: String, texts: List<String>): Boolean {
        val manualFile = findFile("manual.txt")
        val current = if (manualFile != null) {
            readTextFile("manual.txt") ?: run {
                log("[MANUAL ERROR] manual.txt sudah ada tetapi tidak dapat dibaca; file tidak akan ditimpa.")
                return false
            }
        } else ""
        // Duplikat harus diperiksa per nama file + teks ASLI, bukan teks saja.
        // Teks identik pada Map070.json dan CommonEvents.json adalah entri berbeda.
        val known = mutableSetOf<Pair<String, String>>()
        var activeFilename: String? = null
        var activeAsli: String? = null
        current.lines().forEach { line ->
            when {
                line.startsWith("### ") && "|" in line -> {
                    activeFilename = line.substringAfter("|").trim()
                    activeAsli = null
                }
                line.startsWith("ASLI:") -> {
                    activeAsli = line.removePrefix("ASLI:").trim()
                }
                line.startsWith("ARTI:") -> {
                    val filenameInEntry = activeFilename
                    val sourceInEntry = activeAsli
                    if (filenameInEntry != null && sourceInEntry != null) {
                        known.add(filenameInEntry to sourceInEntry)
                    }
                    activeAsli = null
                }
            }
        }
        val pending = texts.distinct().filter {
            it.isNotBlank() && (filename to it.trim()) !in known
        }
        if (pending.isEmpty()) return true
        val start = current.lines().count { it.startsWith("### ") } + 1
        val extra = pending.mapIndexed { index, text ->
            "### ${start + index} | $filename\nASLI: $text\nARTI: \n"
        }.joinToString("\n")
        val saved = tulisTeksRoot("manual.txt", current.trimEnd() + if (current.isBlank()) extra else "\n\n" + extra)
        if (saved) {
            log("[MANUAL] ${pending.size} teks gagal berhasil ditambahkan dan diverifikasi di manual.txt")
        } else {
            log("[MANUAL ERROR] Gagal menyimpan teks ke manual.txt; periksa izin dan ruang penyimpanan.")
        }
        return saved
    }

    private fun tulisTeksRoot(name: String, content: String): Boolean {
        val root = getProjectRoot() ?: return false
        return try {
            val file = root.findFile(name) ?: root.createFile("text/plain", name) ?: return false
            val bytes = content.toByteArray(Charsets.UTF_8)
            val written = contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
                true
            } ?: false
            if (!written) return false
            val verified = bacaByteTerbatas(file, 32 * 1024 * 1024)
            verified != null && verified.contentEquals(bytes)
        } catch (e: Exception) {
            log("[FILE] Gagal menulis/verifikasi $name: ${e.message}")
            false
        }
    }

    private fun mulaiResetManual() {
        if (isRunning) return
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val content = readTextFile("manual.txt")
                        ?: throw IllegalStateException("manual.txt tidak ditemukan atau tidak dapat dibaca.")
                    val backupName = "manual_backup_${System.currentTimeMillis()}.txt"
                    tulisTeksRoot(backupName, content)
                    if (readTextFile(backupName) != content) {
                        throw IllegalStateException("Backup manual gagal diverifikasi; isi manual.txt tetap aman.")
                    }
                    val updated = content.lines().joinToString("\n") {
                        if (it.startsWith("ARTI:")) "ARTI: " else it
                    }
                    tulisTeksRoot("manual.txt", updated)
                    if (readTextFile("manual.txt") != updated) {
                        throw IllegalStateException("Verifikasi reset gagal. Pulihkan dari $backupName.")
                    }
                    log("[MANUAL] Semua ARTI dikosongkan. Backup terverifikasi: $backupName")
                    showTaskPopup("Reset manual selesai", "Semua kolom ARTI dikosongkan. Backup aman: $backupName")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("[MANUAL RESET ERROR] ${e.message ?: e.javaClass.simpleName}")
                showTaskPopup("Reset manual gagal", e.message ?: e.javaClass.simpleName)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    private fun mulaiSamakanManual() {
        if (isRunning) return
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val content = readTextFile("manual.txt")
                        ?: throw IllegalStateException("manual.txt tidak ditemukan atau tidak dapat dibaca.")
                    var asli = ""
                    var count = 0
                    val updated = content.lines().map { line ->
                        when {
                            line.startsWith("ASLI:") -> { asli = line.removePrefix("ASLI:").trim(); line }
                            line.startsWith("ARTI:") && line.removePrefix("ARTI:").isBlank() && asli.isNotBlank() -> {
                                count++
                                "ARTI: $asli"
                            }
                            else -> line
                        }
                    }.joinToString("\n")
                    val backupName = "manual_backup_samakan_${System.currentTimeMillis()}.txt"
                    tulisTeksRoot(backupName, content)
                    if (readTextFile(backupName) != content) {
                        throw IllegalStateException("Backup manual gagal diverifikasi; manual.txt tidak diubah.")
                    }
                    tulisTeksRoot("manual.txt", updated)
                    if (readTextFile("manual.txt") != updated) {
                        throw IllegalStateException("Verifikasi hasil gagal. Pulihkan dari $backupName.")
                    }
                    log("[MANUAL] $count baris kosong disamakan dengan ASLI. Backup: $backupName")
                    showTaskPopup("Samakan manual selesai", "$count baris ARTI kosong disamakan dengan ASLI. Backup: $backupName")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("[MANUAL MATCH ERROR] ${e.message ?: e.javaClass.simpleName}")
                showTaskPopup("Samakan manual gagal", e.message ?: e.javaClass.simpleName)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    private fun manualPrefs() = getSharedPreferences("manual_translator", MODE_PRIVATE)

    private fun showManualTranslatorSettings() {
        val options = arrayOf("Google Translate (tanpa API key)", "DeepL API Free", "DeepL API Pro")
        val currentProvider = manualPrefs().getString("provider", "google") ?: "google"
        val selected = when (currentProvider) { "deepl_free" -> 1; "deepl_pro" -> 2; else -> 0 }
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24) }
        val providerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, options)
            setSelection(selected)
        }
        layout.addView(TextView(this).apply { text = "Mesin penerjemah"; textSize = 14f })
        layout.addView(providerSpinner)
        layout.addView(TextView(this).apply {
            text = "DeepL API key (disimpan lokal di perangkat; tidak dikirim ke GitHub)"
            textSize = 13f; setPadding(0, 16, 0, 4)
        })
        val keyInput = EditText(this).apply {
            hint = "Masukkan API key DeepL"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(manualPrefs().getString("deepl_key", "") ?: "")
        }
        layout.addView(keyInput)
        AlertDialog.Builder(this).setTitle("Pengaturan Penerjemah Manual").setView(layout)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Simpan") { _, _ ->
                val provider = when (providerSpinner.selectedItemPosition) {
                    1 -> "deepl_free"; 2 -> "deepl_pro"; else -> "google"
                }
                val key = keyInput.text?.toString()?.trim().orEmpty()
                if (provider != "google" && key.isBlank()) {
                    Toast.makeText(this, "API key DeepL wajib diisi.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                manualPrefs().edit().putString("provider", provider).putString("deepl_key", key).apply()
                log("[MANUAL] Pengaturan disimpan: ${options[providerSpinner.selectedItemPosition]}.")
            }.show()
    }

    private suspend fun deeplTranslateManual(text: String): String? = withContext(Dispatchers.IO) {
        val prefs = getSharedPreferences("manual_translator", MODE_PRIVATE)
        val key = prefs.getString("deepl_key", null)?.trim().orEmpty()
        if (key.isBlank()) {
            log("[MANUAL] API key DeepL belum diatur. Buka Pengaturan Penerjemah Manual.")
            return@withContext null
        }
        val provider = prefs.getString("provider", "deepl_free") ?: "deepl_free"
        val endpoint = if (provider == "deepl_pro") "https://api.deepl.com/v2/translate"
            else "https://api-free.deepl.com/v2/translate"
        val body = okhttp3.FormBody.Builder().add("text", text).add("target_lang", "ID")
            .add("preserve_formatting", "1").build()
        val request = Request.Builder().url(endpoint)
            .header("Authorization", "DeepL-Auth-Key $key").post(body).build()
        for (attempt in 1..3) {
            if (stopFlag) return@withContext null
            var httpCode = -1
            val translated = try {
                client.newCall(request).execute().use { response ->
                    httpCode = response.code
                    val responseText = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val detail = try { JSONObject(responseText).optString("message").take(180) }
                            catch (_: Exception) { responseText.take(180) }
                        log("[MANUAL/DEEPL] HTTP $httpCode${if (detail.isNotBlank()) ": $detail" else ""}")
                        null
                    } else {
                        JSONObject(responseText).optJSONArray("translations")?.optJSONObject(0)
                            ?.optString("text")?.takeIf { it.isNotBlank() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("[MANUAL/DEEPL] Gangguan koneksi: ${e.message ?: e.javaClass.simpleName}")
                null
            }
            if (!translated.isNullOrBlank()) return@withContext translated
            if (stopFlag || httpCode == 401 || httpCode == 403 || httpCode == 456) return@withContext null
            if (attempt < 3) delay(if (httpCode == 429) 20_000L * attempt else 4_000L)
        }
        null
    }

    // Google Translate GTX tidak membutuhkan API key.
    private suspend fun googleTranslateManual(text: String): String? {
        return withContext(Dispatchers.IO) {
            val url = android.net.Uri.parse("https://translate.googleapis.com/translate_a/single")
                .buildUpon()
                .appendQueryParameter("client", "gtx")
                .appendQueryParameter("sl", "auto")
                .appendQueryParameter("tl", "id")
                .appendQueryParameter("dt", "t")
                .appendQueryParameter("q", text)
                .build()
                .toString()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
                .get()
                .build()
            for (attempt in 1..4) {
                if (stopFlag) return@withContext null
                var httpCode = -1
                val translated = try {
                    client.newCall(request).execute().use { response ->
                        httpCode = response.code
                        if (response.code != 200) null
                        else {
                            val body = response.body?.string() ?: return@use null
                            val data = JSONArray(body)
                            val segments = data.optJSONArray(0) ?: return@use null
                            val joined = buildString {
                                for (i in 0 until segments.length()) {
                                    val segment = segments.optJSONArray(i)
                                    if (segment != null) append(segment.optString(0, ""))
                                }
                            }
                            if (joined.isBlank()) null else joined
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("[MANUAL] Gangguan koneksi: ${e.message ?: "tidak diketahui"} (percobaan $attempt/4)")
                    null
                }
                if (!translated.isNullOrBlank()) return@withContext translated
                if (stopFlag) return@withContext null
                if (httpCode == 429) {
                    log("[MANUAL] Google membatasi permintaan; jeda ${30 * attempt} detik.")
                    delay(30_000L * attempt)
                } else if (attempt < 4) {
                    if (httpCode >= 0) log("[MANUAL] Google HTTP $httpCode; percobaan $attempt/4.")
                    delay(5_000L)
                }
            }
            null
        }
    }

    private suspend fun translateManualSafely(source: String): String? {
        val original = source.trim()
        if (original.isEmpty()) return ""
        kamus[original]?.let { return it }
        kamus.entries.firstOrNull { it.key.equals(original, ignoreCase = true) }?.let { return it.value }
        if (namaKarakter.any { it.equals(original, ignoreCase = true) }) return source

        val (protected, tokens) = amankanKode(source)
        val provider = manualPrefs().getString("provider", "google") ?: "google"
        val translated = (if (provider == "google") googleTranslateManual(protected)
            else deeplTranslateManual(protected)) ?: return null
        if (!kodeLengkap(translated, tokens)) {
            log("[MANUAL] Token RPG Maker berubah/hilang; teks asli dipertahankan.")
            return null
        }
        val restored = pulihkanKode(translated, tokens).trim()
        val expectedCodes = POLA_KODE_RPGM.findAll(source).map { it.value }.toList()
        val actualCodes = POLA_KODE_RPGM.findAll(restored).map { it.value }.toList()
        if (restored.isBlank() || expectedCodes != actualCodes) {
            log("[MANUAL] Verifikasi kode gagal; teks asli dipertahankan.")
            return null
        }
        return restored
    }

    private fun mulaiIsiManual() {
        if (isRunning || projectUri == null) return
        stopFlag = false
        isRunning = true
        startTranslationKeepAlive()
        scope.launch(Dispatchers.IO) {
            try {
                val content = readTextFile("manual.txt")
                if (content.isNullOrBlank()) { log("[!] manual.txt kosong/tidak ditemukan"); showTaskPopup("Isi manual tidak dapat dimulai", "manual.txt kosong atau tidak ditemukan."); return@launch }
                if (kamus.isEmpty() || namaKarakter.isEmpty()) loadKeysAndKamus()
                val lines = content.removePrefix("\uFEFF").lines().toMutableList()
                val pending = mutableListOf<Pair<Int, String>>()
                var original = ""
                lines.forEachIndexed { index, line ->
                    when {
                        line.startsWith("ASLI:") -> original = line.removePrefix("ASLI:").trim()
                        line.startsWith("ARTI:") -> {
                            if (line.removePrefix("ARTI:").isBlank() && original.isNotBlank()) {
                                pending.add(index to original)
                            }
                            original = ""
                        }
                    }
                }
                if (pending.isEmpty()) { log("[MANUAL] Tidak ada kolom ARTI kosong."); showTaskPopup("Isi manual selesai", "Tidak ada kolom ARTI kosong yang perlu diterjemahkan."); return@launch }

                val backup = "manual_backup_${System.currentTimeMillis()}.txt"
                tulisTeksRoot(backup, content)
                if (readTextFile(backup) != content) {
                    throw IllegalStateException("Backup manual gagal diverifikasi; manual.txt tidak diubah.")
                }
                val providerLabel = when (manualPrefs().getString("provider", "google")) {
                    "deepl_free" -> "DeepL API Free"
                    "deepl_pro" -> "DeepL API Pro"
                    else -> "Google Translate GTX"
                }
                log("[MANUAL] $providerLabel | Backup terverifikasi: $backup | antrean ${pending.size} teks")

                var completed = 0
                var succeeded = 0
                for ((index, entry) in pending.withIndex()) {
                    if (stopFlag) break
                    val translated = translateManualSafely(entry.second)
                    if (stopFlag) break
                    if (!translated.isNullOrBlank()) {
                        lines[entry.first] = "ARTI: $translated"
                        succeeded++
                    }
                    completed++
                    val current = lines.joinToString("\n")
                    if (!tulisTeksRoot("manual.txt", current) || readTextFile("manual.txt") != current) {
                        throw IllegalStateException("Verifikasi manual.txt gagal pada entri ${index + 1}; backup tersedia: $backup")
                    }
                    setProgress(completed, pending.size, "Isi manual: $completed/${pending.size}")
                    if (!stopFlag && index < pending.lastIndex) delay(1_500L)
                }
                if (stopFlag) {
                    log("[MANUAL] Dihentikan. Hasil parsial tersimpan; berhasil $succeeded dari $completed.")
                    showTaskPopup("Isi manual dihentikan", "Hasil parsial sudah disimpan. Berhasil $succeeded dari $completed teks.")
                } else {
                    log("[MANUAL] Selesai. Berhasil $succeeded dari ${pending.size}; yang gagal tetap kosong.")
                    showTaskPopup("Isi manual selesai", "Berhasil menerjemahkan $succeeded dari ${pending.size} teks. Periksa manual.txt.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("[MANUAL ERROR] ${e.message ?: e.javaClass.simpleName}")
                showTaskPopup("Isi manual mengalami error", e.message ?: e.javaClass.simpleName)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    private fun mulaiTerjemahPluginJs() {
        if (isRunning || projectUri == null) return
        stopFlag = false
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                if (apiKeys.isEmpty()) withContext(Dispatchers.IO) { loadKeysAndKamus() }
                if (apiKeys.isEmpty()) { log("[!] api_keys.txt belum ada atau kosong"); return@launch }
                val source = withContext(Dispatchers.IO) { readTextFile("teks_plugin.txt") }
                if (source.isNullOrBlank()) { log("[!] teks_plugin.txt tidak ditemukan"); return@launch }
                val entries = source.lineSequence().mapNotNull { line ->
                    val p = line.split(" ||| ", limit = 2)
                    if (p.size == 2 && p[0].startsWith("TX_")) p[0] to p[1] else null
                }.toList()
                if (entries.isEmpty()) { log("[!] Tidak ada entri TX_ yang dapat diterjemahkan."); return@launch }
                val output = entries.toMutableList()
                for ((index, batch) in entries.chunked(10).withIndex()) {
                    if (stopFlag) break
                    val results = translateBatch(batch.map { it.second to null })
                    batch.forEachIndexed { i, pair ->
                        val at = output.indexOfFirst { it.first == pair.first }
                        if (at >= 0 && i < results.size && results[i].isNotBlank()) {
                            output[at] = pair.first to results[i]
                        }
                    }
                    val pluginCheckpoint = output.joinToString("\n") { "${it.first} ||| ${it.second}" }
                    val checkpointSaved = withContext(Dispatchers.IO) {
                        tulisTeksRoot("teks_plugin.txt", pluginCheckpoint)
                    }
                    if (!checkpointSaved) {
                        throw IllegalStateException("Checkpoint teks_plugin.txt gagal disimpan/diverifikasi pada batch ${index + 1}.")
                    }
                    setProgress(min((index + 1) * 10, entries.size), entries.size, "Plugin JS")
                }
                if (stopFlag) log("[JS] Dihentikan. Hasil parsial tersimpan di teks_plugin.txt.")
                else log("[JS] Terjemahan teks_plugin.txt selesai.")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[JS ERROR] $detail")
                showTaskPopup("Terjemahan plugin JS gagal", detail)
            }
            finally { isRunning = false
                stopTranslationKeepAlive() }
        }
    }

    private fun mulaiImporPluginJs() {
        if (isRunning || projectUri == null) return
        stopFlag = false
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: return@withContext
                    val all = mutableListOf<DocumentFile>()
                    semuaFile(root, all)
                    val plugin = all.firstOrNull { it.name == "CNTL_TranslationOverride.js" }
                    if (plugin == null) { log("[!] CNTL_TranslationOverride.js tidak ditemukan"); return@withContext }
                    val txt = readTextFile("teks_plugin.txt")
                    if (txt.isNullOrBlank()) { log("[!] teks_plugin.txt kosong/tidak ditemukan"); return@withContext }
                    val map = txt.lineSequence().mapNotNull {
                        val p = it.split(" ||| ", limit = 2)
                        if (p.size == 2 && p[0].startsWith("TX_")) p[0] to p[1] else null
                    }.toMap()
                    if (map.isEmpty()) { log("[!] Format teks_plugin.txt tidak sesuai. Ekstrak ulang."); return@withContext }
                    if (plugin.length() > 4_000_000L) {
                        throw IllegalStateException("File plugin terlalu besar (maksimal 4 MB) untuk impor aman.")
                    }
                    val original = bacaFile(plugin) ?: throw IllegalStateException("Plugin asli tidak dapat dibaca.")
                    // Jangan memakai .bak lama yang mungkin berasal dari versi plugin sebelumnya.
                    var backupName = plugin.name + ".bak"
                    var backupSuffix = 2
                    while (plugin.parentFile?.findFile(backupName) != null) {
                        backupName = plugin.name + ".bak_" + backupSuffix
                        backupSuffix++
                    }
                    val backup = plugin.parentFile?.createFile("text/plain", backupName)
                        ?: throw IllegalStateException("Tidak dapat membuat backup plugin.")
                    val backupWritten = contentResolver.openOutputStream(backup.uri, "wt")?.use {
                        it.write(original.toByteArray(Charsets.UTF_8))
                        true
                    } ?: false
                    val verifiedBackup = if (backupWritten) bacaFile(backup) else null
                    if (verifiedBackup != original) {
                        backup.delete()
                        throw IllegalStateException("Verifikasi backup plugin gagal. File asli tidak diubah.")
                    }

                    val regex = Regex("""(["'])(.*?)(?<!\\)\1""")
                    var index = 0
                    val updated = original.split("\n").joinToString("\n") { line ->
                        val trimmed = line.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) line
                        else regex.replace(line) { match ->
                            val key = "TX_" + index.toString().padStart(4, '0')
                            index++
                            val value = map[key]
                            if (value == null) match.value else {
                                val quote = match.groupValues[1]
                                quote + value.replace("\\", "\\\\").replace(quote, "\\$quote") + quote
                            }
                        }
                    }
                    val written = contentResolver.openOutputStream(plugin.uri, "wt")?.use {
                        it.write(updated.toByteArray(Charsets.UTF_8))
                        true
                    } ?: false
                    val verified = if (written) bacaFile(plugin) else null
                    if (verified != updated) {
                        contentResolver.openOutputStream(plugin.uri, "wt")?.use {
                            it.write(original.toByteArray(Charsets.UTF_8))
                        }
                        val restored = bacaFile(plugin)
                        throw IllegalStateException(
                            if (restored == original) "Verifikasi impor gagal; file asli berhasil dipulihkan."
                            else "Verifikasi impor gagal dan pemulihan otomatis tidak berhasil. Pulihkan dari $backupName."
                        )
                    }
                    log("[JS] Impor selesai dan diverifikasi. Backup: $backupName")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[JS ERROR] $detail")
                showTaskPopup("Pemasangan plugin JS gagal", detail)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    private fun parseCsv(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '"' && quoted && i + 1 < text.length && text[i + 1] == '"' -> {
                    field.append('"')
                    i++
                }
                ch == '"' && quoted -> quoted = false
                ch == '"' && field.isEmpty() -> quoted = true
                ch == ',' && !quoted -> {
                    row.add(field.toString())
                    field.setLength(0)
                }
                (ch == '\n' || ch == '\r') && !quoted -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row.add(field.toString())
                    field.setLength(0)
                    rows.add(row)
                    row = mutableListOf()
                }
                else -> field.append(ch)
            }
            i++
        }
        if (quoted) throw IllegalArgumentException("CSV memiliki tanda kutip yang tidak berpasangan.")
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            rows.add(row)
        }
        return rows
    }

    private fun encodeCsv(rows: List<List<String>>): String = rows.joinToString("\r\n") { row ->
        row.joinToString(",") { v ->
            if (v.contains(',') || v.contains('"') || v.contains('\n') || v.contains('\r')) "\"" + v.replace("\"", "\"\"") + "\"" else v
        }
    } + "\r\n"


    private fun pasangCsvKeGame() {
        if (isRunning) {
            Toast.makeText(this, "Tunggu proses lain selesai", Toast.LENGTH_SHORT).show()
            return
        }
        val root = getProjectRoot() ?: return
        val source = root.findFile("hasil_csv")?.findFile("game_messages.csv")
        val target = root.findFile("game_messages.csv")
        if (source == null || target == null) {
            log("[CSV] Hasil atau file game_messages.csv asli tidak ditemukan.")
            return
        }
        AlertDialog.Builder(this).setTitle("Pasang CSV")
            .setMessage("Timpa game_messages.csv dengan hasil terjemahan? Backup asli game_messages.csv.asli akan dipertahankan.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Pasang") { _, _ ->
                if (isRunning) return@setPositiveButton
                isRunning = true
        startTranslationKeepAlive()
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val batasCsv = 32L * 1024L * 1024L
                            if (source.length() > batasCsv || target.length() > batasCsv) {
                                throw IllegalStateException("CSV melebihi batas aman 32 MB.")
                            }
                            val sourceBytes = bacaByteTerbatas(source, 32 * 1024 * 1024)
                                ?: throw IllegalStateException("Hasil CSV tidak terbaca atau melebihi 32 MB.")
                            val originalBytes = bacaByteTerbatas(target, 32 * 1024 * 1024)
                                ?: throw IllegalStateException("CSV saat ini tidak terbaca atau melebihi 32 MB.")
                            if (sourceBytes.size > batasCsv || originalBytes.size > batasCsv) {
                                throw IllegalStateException("Ukuran aktual CSV melebihi batas aman 32 MB.")
                            }

                            val existingBackup = root.findFile("game_messages.csv.asli")
                            val backup = existingBackup ?: root.createFile("text/csv", "game_messages.csv.asli")
                                ?: throw IllegalStateException("Tidak dapat membuat backup CSV.")
                            if (existingBackup == null) {
                                try {
                                    contentResolver.openOutputStream(backup.uri, "wt")?.use { it.write(originalBytes); it.flush() }
                                        ?: throw IllegalStateException("Gagal menulis backup CSV.")
                                    val verifiedBackup = bacaByteTerbatas(backup, 32 * 1024 * 1024)
                                    if (verifiedBackup == null || !verifiedBackup.contentEquals(originalBytes)) {
                                        throw IllegalStateException("Verifikasi backup gagal.")
                                    }
                                } catch (backupError: Exception) {
                                    backup.delete()
                                    throw IllegalStateException("Backup gagal dibuat dan file CSV belum diubah: ${backupError.message}")
                                }
                            } else {
                                if (backup.length() > batasCsv) {
                                    throw IllegalStateException("Backup CSV lama melebihi 32 MB. CSV saat ini tidak diubah.")
                                }
                                val verifiedBackup = bacaByteTerbatas(backup, 32 * 1024 * 1024)
                                if (verifiedBackup == null || verifiedBackup.isEmpty() || verifiedBackup.size > batasCsv) {
                                    throw IllegalStateException("Backup lama kosong, terlalu besar, atau tidak terbaca. CSV saat ini tidak diubah.")
                                }
                            }

                            try {
                                contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(sourceBytes) }
                                    ?: throw IllegalStateException("Gagal memasang hasil CSV.")
                                val installed = bacaByteTerbatas(target, 32 * 1024 * 1024)
                                if (installed == null || !installed.contentEquals(sourceBytes)) {
                                    throw IllegalStateException("Verifikasi hasil pemasangan gagal.")
                                }
                                log("[CSV] Hasil terpasang dan terverifikasi. Backup asli dipertahankan.")
                            } catch (installError: Exception) {
                                val rollbackError = try {
                                    contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
                                        out.write(originalBytes)
                                        out.flush()
                                    } ?: throw IllegalStateException("Tidak dapat membuka file untuk pemulihan.")
                                    val restored = bacaByteTerbatas(target, 32 * 1024 * 1024)
                                    if (restored == null || !restored.contentEquals(originalBytes)) {
                                        throw IllegalStateException("Pemulihan otomatis tidak terverifikasi.")
                                    }
                                    null
                                } catch (e: Exception) {
                                    e
                                }
                                if (rollbackError == null) {
                                    throw IllegalStateException("${installError.message}. File sebelum pemasangan berhasil dipulihkan dan diverifikasi.")
                                } else {
                                    throw IllegalStateException("${installError.message}; PEMULIHAN GAGAL: ${rollbackError.message}")
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val detail = e.message ?: e.javaClass.simpleName
                        log("[CSV ERROR] $detail")
                        showTaskPopup("Pemasangan CSV gagal", detail)
                    } finally {
                        isRunning = false
                stopTranslationKeepAlive()
                    }
                }
            }.show()
    }

    private fun pulihkanCsvAsli() {
        if (isRunning) {
            Toast.makeText(this, "Tunggu proses lain selesai", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: return@withContext
                    val backup = root.findFile("game_messages.csv.asli")
                    val target = root.findFile("game_messages.csv")
                    if (backup == null || target == null) {
                        log("[CSV] Backup asli tidak ditemukan.")
                        return@withContext
                    }
                    val batasCsv = 32L * 1024L * 1024L
                    if (backup.length() > batasCsv || target.length() > batasCsv) {
                        throw IllegalStateException("CSV melebihi batas aman 32 MB.")
                    }
                    val bytes = bacaByteTerbatas(backup, 32 * 1024 * 1024)
                        ?: throw IllegalStateException("Backup CSV tidak terbaca atau melebihi 32 MB.")
                    val previous = bacaByteTerbatas(target, 32 * 1024 * 1024)
                        ?: throw IllegalStateException("CSV saat ini tidak terbaca atau melebihi 32 MB.")
                    if (bytes.size > batasCsv || previous.size > batasCsv) {
                        throw IllegalStateException("Ukuran aktual CSV melebihi batas aman 32 MB.")
                    }
                    try {
                        contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) }
                            ?: throw IllegalStateException("Tidak dapat menulis CSV asli.")
                        val restored = bacaByteTerbatas(target, 32 * 1024 * 1024)
                        if (restored == null || !restored.contentEquals(bytes)) {
                            throw IllegalStateException("Verifikasi pemulihan CSV gagal.")
                        }
                        log("[CSV] File asli berhasil dipulihkan dan diverifikasi.")
                    } catch (restoreError: Exception) {
                        val rollbackError = try {
                            contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
                                out.write(previous)
                                out.flush()
                            } ?: throw IllegalStateException("Tidak dapat membuka file untuk rollback.")
                            val rolledBack = bacaByteTerbatas(target, 32 * 1024 * 1024)
                            if (rolledBack == null || !rolledBack.contentEquals(previous)) {
                                throw IllegalStateException("Rollback tidak terverifikasi.")
                            }
                            null
                        } catch (e: Exception) {
                            e
                        }
                        if (rollbackError == null) {
                            throw IllegalStateException("${restoreError.message}. File sebelumnya berhasil dikembalikan dan diverifikasi.")
                        } else {
                            throw IllegalStateException("${restoreError.message}; ROLLBACK GAGAL: ${rollbackError.message}")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[CSV ERROR] $detail")
                showTaskPopup("Pemulihan CSV gagal", detail)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    private fun cekCsvKepanjangan() {
        if (isRunning) {
            Toast.makeText(this, "Tunggu proses lain selesai", Toast.LENGTH_SHORT).show()
            return
        }
        if (projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: throw IllegalStateException("Folder proyek tidak tersedia.")
                    val file = root.findFile("hasil_csv")?.findFile("game_messages.csv")
                        ?: throw IllegalStateException("Hasil CSV belum tersedia.")
                    if (file.length() > 32_000_000L) {
                        throw IllegalStateException("CSV melebihi batas aman 32 MB.")
                    }
                    val csvText = bacaFile(file) ?: throw IllegalStateException("Hasil CSV tidak dapat dibaca.")
                    val rows = parseCsv(csvText.removePrefix("\uFEFF"))
                    if (rows.isEmpty()) throw IllegalStateException("Hasil CSV kosong.")
                    val col = rows[0].indexOfFirst { it.trim().equals("en", ignoreCase = true) }
                    if (col < 0) throw IllegalStateException("Kolom en tidak ditemukan.")
                    val longRows = rows.drop(1).filter { row ->
                        (row.getOrNull(col)?.count { it == '\n' } ?: 0) >= 4
                    }
                    val report = longRows.joinToString("\n\n") { row ->
                        "${row.getOrNull(3).orEmpty()}\n${row.getOrNull(col).orEmpty()}"
                    }
                    simpanLaporan("dialog_kepanjangan.txt", report)
                    log("[CSV] ${longRows.size} teks lebih dari 4 baris. Laporan: dialog_kepanjangan.txt")
                }
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[CSV ERROR] $detail")
                showTaskPopup("Pemeriksaan dialog CSV gagal", detail)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
            }
        }
    }

    private fun mulaiTranslateCsv() {
        if (isRunning || projectUri == null) return
        stopFlag = false
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (apiKeys.isEmpty()) loadKeysAndKamus()
                }
                if (apiKeys.isEmpty()) {
                    log("[CSV] api_keys.txt belum ada atau kosong")
                    showTaskPopup("Terjemahan CSV tidak dimulai", "api_keys.txt belum ada atau kosong.")
                    return@launch
                }

                val loaded = withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: throw IllegalStateException("Folder proyek tidak tersedia.")
                    val file = root.findFile("game_messages.csv")
                        ?: throw IllegalStateException("game_messages.csv tidak ditemukan di folder utama.")
                    val csvText = bacaFile(file) ?: throw IllegalStateException("game_messages.csv tidak dapat dibaca.")
                    if (csvText.length > 32 * 1024 * 1024) {
                        throw IllegalStateException("game_messages.csv terlalu besar (maksimal 32 MB) untuk diproses aman di ponsel.")
                    }
                    val rows = parseCsv(csvText.removePrefix("\uFEFF")).map { it.toMutableList() }.toMutableList()
                    if (rows.isEmpty()) throw IllegalStateException("File CSV kosong.")
                    val col = rows[0].indexOfFirst {
                        it.trim().removePrefix("\uFEFF").equals("en", ignoreCase = true)
                    }
                    if (col < 0) throw IllegalStateException("Kolom 'en' tidak ditemukan. Periksa header CSV.")
                    val allTexts = rows.drop(1)
                        .mapNotNull { it.getOrNull(col) }
                        .filter { it.isNotBlank() && POLA_KODE_RPGM.replace(it, "").isNotBlank() }
                        .distinct()
                    Triple(root, rows, Pair(col, allTexts))
                }
                val root = loaded.first
                val rows = loaded.second
                val col = loaded.third.first
                val allTexts = loaded.third.second

                val cache = withContext(Dispatchers.IO) {
                    val result = mutableMapOf<String, String>()
                    readTextFile("cache_csv_android.json")?.let { saved ->
                        try {
                            JsonParser.parseString(saved).asJsonObject.entrySet().forEach { entry ->
                                if (entry.value.isJsonPrimitive && entry.value.asJsonPrimitive.isString) {
                                    result[entry.key] = entry.value.asString
                                }
                            }
                        } catch (e: Exception) {
                            log("[CSV] Cache tidak dapat dibaca; mulai cache baru: ${e.message}")
                        }
                    }
                    result
                }

                val texts = allTexts.filter { it !in cache }
                log("[CSV] Teks baru/perlu dicoba ulang: ${texts.size} | cache: ${cache.size}")
                var completedBatches = 0
                val batches = texts.chunked(25)
                for ((index, batch) in batches.withIndex()) {
                    if (stopFlag) break
                    val translated = translateBatch(batch.map { it to 62 })
                    batch.zip(translated).forEach { (original, result) ->
                        if (result.isNotBlank() && result != original) cache[original] = result
                    }
                    val cacheSaved = withContext(Dispatchers.IO) {
                        tulisTeksRoot("cache_csv_android.json", gson.toJson(cache))
                    }
                    if (!cacheSaved) {
                        throw IllegalStateException("Cache CSV gagal disimpan/diverifikasi. Proses dihentikan agar terjemahan batch ini tidak dianggap aman untuk dilanjutkan.")
                    }
                    completedBatches = index + 1
                    setProgress(min(completedBatches * 25, texts.size), texts.size, "CSV")
                }

                val stopped = stopFlag
                rows.drop(1).forEach { row ->
                    if (row.size > col) cache[row[col]]?.let { row[col] = it }
                }
                withContext(Dispatchers.IO) {
                    val folder = root.findFile("hasil_csv") ?: root.createDirectory("hasil_csv")
                        ?: throw IllegalStateException("Gagal membuat folder hasil_csv.")
                    val out = folder.findFile("game_messages.csv")
                        ?: folder.createFile("text/csv", "game_messages.csv")
                        ?: throw IllegalStateException("Gagal membuat hasil_csv/game_messages.csv.")
                    val bytes = encodeCsv(rows).toByteArray(Charsets.UTF_8)
                    contentResolver.openOutputStream(out.uri, "wt")?.use { stream ->
                        stream.write(bytes)
                        stream.flush()
                    } ?: throw IllegalStateException("Tidak dapat menyimpan hasil CSV.")
                    val saved = bacaByteTerbatas(out, 32 * 1024 * 1024)
                    if (saved == null || !saved.contentEquals(bytes)) {
                        throw IllegalStateException("Verifikasi hasil CSV gagal.")
                    }
                }
                if (stopped) {
                    log("[CSV] Dihentikan. Hasil parsial disimpan dan diverifikasi di hasil_csv/game_messages.csv")
                    statusText.text = "CSV dihentikan • hasil parsial disimpan"
                    showTaskPopup("Terjemahan CSV dihentikan", "Hasil parsial sudah disimpan dan diverifikasi di hasil_csv/game_messages.csv.")
                } else {
                    log("[CSV] Selesai. Hasil disimpan dan diverifikasi di hasil_csv/game_messages.csv")
                    statusText.text = "Terjemahan CSV selesai"
                    showTaskPopup("Terjemahan CSV selesai", "File hasil_csv/game_messages.csv berhasil disimpan dan diverifikasi.")
                }
            } catch (e: Exception) {
                log("[CSV ERROR] ${e.message ?: e.javaClass.simpleName}")
                statusText.text = "Terjemahan CSV gagal"
                showTaskPopup("Terjemahan CSV mengalami error", e.message ?: e.javaClass.simpleName)
            } finally {
                isRunning = false
                stopTranslationKeepAlive()
                setProgress(0, 0, "Siap")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
