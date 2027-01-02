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
    private val MODELS: List<String>
        get() = geminiModelPrefs().let { p -> listOf(p.getString("primary_model", "gemini-3.5-flash-lite").orEmpty(), p.getString("backup_model", "gemini-3.1-flash-lite").orEmpty()).map { it.trim().removePrefix("models/") }.filter { it.isNotBlank() }.distinct() }

    private fun geminiModelPrefs() = getSharedPreferences("gemini_model_settings", MODE_PRIVATE)

    private fun showGeminiModelSettings() {
        val prefs = geminiModelPrefs()
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 8, 24, 0) }
        layout.addView(TextView(this).apply { text = "Model utama (ID model Gemini)"; textSize = 13f })
        val primary = EditText(this).apply { setSingleLine(true); hint = "gemini-3.5-flash-lite"; setText(prefs.getString("primary_model", "gemini-3.5-flash-lite")) }
        layout.addView(primary)
        layout.addView(TextView(this).apply { text = "Model cadangan (dicoba jika model utama gagal)"; textSize = 13f; setPadding(0, 14, 0, 0) })
        val backup = EditText(this).apply { setSingleLine(true); hint = "gemini-3.1-flash-lite"; setText(prefs.getString("backup_model", "gemini-3.1-flash-lite")) }
        layout.addView(backup)
        AlertDialog.Builder(this).setTitle("Pengaturan Model Gemini")
            .setMessage("Gunakan ID model resmi Gemini. Perubahan berlaku untuk proses berikutnya tanpa build ulang APK.")
            .setView(layout).setNegativeButton("Batal", null)
            .setNeutralButton("Uji Model") { _, _ ->
                val p = primary.text?.toString()?.trim()?.removePrefix("models/").orEmpty()
                val b = backup.text?.toString()?.trim()?.removePrefix("models/").orEmpty()
                if (p.isBlank()) { Toast.makeText(this, "Model utama wajib diisi.", Toast.LENGTH_LONG).show() }
                else {
                    prefs.edit().putString("primary_model", p).putString("backup_model", b).apply()
                    if (apiKeys.isEmpty()) loadKeysAndKamus()
                    scope.launch {
                        try {
                            log("[MODEL] Menguji model Gemini...")
                            val result = translationEngine.panggilGemini("Balas hanya dengan kata: OK")
                            if (result.isNullOrBlank()) showTaskPopup("Uji model gagal", "Tidak ada respons valid. Periksa ID model, API key, kuota, dan log.")
                            else showTaskPopup("Uji model berhasil", "Gemini merespons: ${result.take(120)}")
                        } catch (e: Exception) { showTaskPopup("Uji model gagal", e.message ?: e.javaClass.simpleName) }
                    }
                }
            }
            .setPositiveButton("Simpan") { _, _ ->
                val p = primary.text?.toString()?.trim()?.removePrefix("models/").orEmpty()
                val b = backup.text?.toString()?.trim()?.removePrefix("models/").orEmpty()
                if (p.isBlank()) Toast.makeText(this, "Model utama wajib diisi.", Toast.LENGTH_LONG).show()
                else { prefs.edit().putString("primary_model", p).putString("backup_model", b).apply(); log("[MODEL] Model Gemini disimpan. Utama=$p; cadangan=${b.ifBlank { "(tidak ada)" }}"); Toast.makeText(this, "Pengaturan model Gemini disimpan.", Toast.LENGTH_LONG).show() }
            }.show()
    }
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
    // Mesin penerjemahan dipisahkan dari Activity UI; tahap ini belum memindahkan pemilik job ke Service.
    private val translationEngine by lazy {
        TranslationEngine(
            modelsProvider = { MODELS },
            DELAY_MS = DELAY_MS,
            GAYA = GAYA,
            apiKeys = apiKeys,
            kamus = kamus,
            namaKarakter = namaKarakter,
            konteks = konteks,
            client = client,
            gson = gson,
            amankanKode = ::amankanKode,
            pulihkanKode = ::pulihkanKode,
            kodeLengkap = ::kodeLengkap,
            rapikanHasil = ::rapikanHasil,
            log = ::log
        )
    }


    // UI
    private lateinit var logBox: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var btnPilihFolder: Button
    private lateinit var btnTranslate: Button
    private lateinit var btnRapikan: Button
    private lateinit var btnPasang: Button
    private lateinit var btnStop: Button
    // Status runtime dipakai bersama oleh Activity dan foreground service.
    private val runtimeState by lazy { TranslationRuntimeState(applicationContext) }
    private var translationReceiverRegistered = false
    private val translationEventReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != TranslationKeepAliveService.ACTION_EVENT) return
            intent.getStringExtra(TranslationKeepAliveService.EXTRA_LOG)?.let { message ->
                if (::logBox.isInitialized) {
                    logBox.append("$message\n")
                    logBox.post { (logBox.parent as? ScrollView)?.fullScroll(android.view.View.FOCUS_DOWN) }
                }
            }
            if (intent.hasExtra(TranslationKeepAliveService.EXTRA_CURRENT)) {
                val current = intent.getIntExtra(TranslationKeepAliveService.EXTRA_CURRENT, 0)
                val total = intent.getIntExtra(TranslationKeepAliveService.EXTRA_TOTAL, 0)
                val label = intent.getStringExtra(TranslationKeepAliveService.EXTRA_LABEL).orEmpty()
                if (::progressBar.isInitialized) progressBar.progress =
                    if (total > 0) (current * 100 / total).coerceIn(0, 100) else 0
                if (::statusText.isInitialized) statusText.text = label.ifBlank { "$current / $total" }
            }
            intent.getStringExtra(TranslationKeepAliveService.EXTRA_ERROR)?.let { detail ->
                showTaskPopup("Translate mengalami error", detail)
            }
            if (intent.getBooleanExtra(TranslationKeepAliveService.EXTRA_COMPLETE, false)) {
                showTaskPopup("Semua tugas selesai", "Seluruh proses translate telah selesai. Periksa folder hasil untuk melihat file terjemahan.")
            }
            if (intent.getBooleanExtra(TranslationKeepAliveService.EXTRA_FINISHED, false)) {
                isRunning = false
                when (runtimeState.lastStatus) {
                    "stopped" -> {
                        if (::statusText.isInitialized) statusText.text = "Dihentikan • ${runtimeState.lastTask}"
                        showTaskPopup("Translate dihentikan", "Proses dihentikan. Jalankan kembali untuk melanjutkan dari checkpoint/cache.")
                    }
                    "error" -> {
                        if (::statusText.isInitialized) statusText.text = "Gagal • ${runtimeState.lastTask}"
                    }
                    "interrupted" -> {
                        if (::statusText.isInitialized) statusText.text = "Terputus • ${runtimeState.lastTask}"
                    }
                    else -> {
                        if (::statusText.isInitialized) statusText.text = "Selesai • ${runtimeState.lastTask}"
                    }
                }
            }
        }
    }
    private var isRunning: Boolean
        get() = runtimeState.isRunning
        set(value) { runtimeState.isRunning = value }
    private var stopFlag: Boolean
        get() = runtimeState.stopRequested
        set(value) { runtimeState.stopRequested = value }
    @Volatile private var googleGtxBlockedUntilMs: Long = 0L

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
        // Jangan menghapus status saat Activity dibuat ulang jika foreground service
        // masih aktif. Jika proses/service sudah tidak ada, checkpoint tetap menjadi
        // sumber pemulihan dan flag lama dibersihkan agar tombol mulai dapat digunakan.
        val serviceActive = runCatching {
            val manager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            manager.getRunningServices(Int.MAX_VALUE).any {
                it.service.className == TranslationKeepAliveService::class.java.name
            }
        }.getOrDefault(false)
        if (!serviceActive && runtimeState.isRunning) {
            val wasStopRequested = runtimeState.stopRequested
            runtimeState.isRunning = false
            runtimeState.recordTerminal(
                if (wasStopRequested) "stopped" else "interrupted",
                runtimeState.lastTask,
                if (wasStopRequested) "" else "Layanan terjemahan terhenti sebelum menyelesaikan tugas. Lanjutkan dari checkpoint/cache."
            )
        }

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
        val savedRatio = getSharedPreferences("translation_options", MODE_PRIVATE)
            .getInt("face_width", 62)
        ratio.setSelection(when (savedRatio) { 32 -> 0; 38 -> 1; else -> 2 })
        ratio.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val values = listOf(32 to 42, 38 to 50, 62 to 76)[position]
                lebarWajah = values.first
                lebarPolos = values.second
                getSharedPreferences("translation_options", MODE_PRIVATE).edit()
                    .putInt("face_width", lebarWajah)
                    .putInt("plain_width", lebarPolos)
                    .apply()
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
        action(jsonPage, "Pengaturan Model Gemini") { showGeminiModelSettings() }
        action(jsonPage, "Pengaturan Penerjemah Manual") { showManualTranslatorSettings() }
        action(jsonPage, "Pasang manual.txt ke Folder hasil") { mulaiPasangManual() }
        action(jsonPage, "Periksa manual.txt → cek_manual.txt") { mulaiCekManual() }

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
        action(csvPage, "6. Cari & Edit Terjemahan CSV") { dialogCariEditCsv() }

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
        ContextCompat.registerReceiver(
            this,
            translationEventReceiver,
            android.content.IntentFilter(TranslationKeepAliveService.ACTION_EVENT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        translationReceiverRegistered = true

        // Pulihkan snapshot progres jika layar dibuka kembali saat Service masih bekerja.
        if (runtimeState.isRunning) {
            val current = runtimeState.progressCurrent
            val total = runtimeState.progressTotal
            val label = runtimeState.progressLabel
            progressBar.progress = if (total > 0) (current * 100 / total).coerceIn(0, 100) else 0
            statusText.text = label.ifBlank { "Penerjemahan masih berjalan..." }
            log("[SERVICE] Proses latar masih aktif. Progres terakhir: $label")
        }
 else {
            when (runtimeState.lastStatus) {
                "completed" -> {
                    statusText.text = "Selesai • ${runtimeState.lastTask}"
                    log("[SERVICE] Proses ${runtimeState.lastTask} terakhir selesai.")
                }
                "stopped" -> {
                    statusText.text = "Dihentikan • ${runtimeState.lastTask}"
                    log("[SERVICE] Proses ${runtimeState.lastTask} dihentikan. Checkpoint/cache dipertahankan.")
                }
                "error" -> {
                    statusText.text = "Gagal • ${runtimeState.lastTask}"
                    log("[SERVICE] Proses ${runtimeState.lastTask} gagal: ${runtimeState.lastError}")
                }
                "interrupted" -> {
                    statusText.text = "Terputus • ${runtimeState.lastTask}"
                    log("[SERVICE] Proses ${runtimeState.lastTask} terputus. Lanjutkan dari checkpoint/cache.")
                }
            }
        }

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
    private val projectStorage by lazy {
        ProjectStorage(context = applicationContext)
    }

    private fun getProjectRoot(): DocumentFile? = projectStorage.root()

    private fun findFile(name: String): DocumentFile? = projectStorage.findFile(name)

    private fun findOrCreateFolder(name: String): DocumentFile? = projectStorage.findOrCreateFolder(name)

    private fun readTextFile(name: String): String? = projectStorage.readTextFile(name)

    private fun writeTextFile(folder: DocumentFile?, name: String, content: String): Boolean =
        projectStorage.writeTextFile(folder, name, content)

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
        // Simpan snapshot agar tahap worker berikutnya tidak bergantung pada Activity lama.
        runtimeState.updateProgress(current, total, label)
        // Layanan foreground menerima snapshot yang sama untuk memperbarui notifikasi.
        if (runtimeState.isRunning) {
            runCatching {
                startService(Intent(this, TranslationKeepAliveService::class.java).apply {
                    action = TranslationKeepAliveService.ACTION_UPDATE_PROGRESS
                    putExtra(TranslationKeepAliveService.EXTRA_CURRENT, current)
                    putExtra(TranslationKeepAliveService.EXTRA_TOTAL, total)
                    putExtra(TranslationKeepAliveService.EXTRA_LABEL, label)
                })
            }
        }
        runOnUiThread {
            if (total > 0) {
                progressBar.progress = (current * 100 / total).coerceIn(0, 100)
            } else {
                progressBar.progress = 0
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
    private suspend fun panggilGemini(prompt: String, modeJson: Boolean = false): String? =
        translationEngine.panggilGemini(prompt, modeJson)

    private suspend fun translateSingle(text: String, lebarMaks: Int?, failedTexts: MutableList<String>? = null): String =
        translationEngine.translateSingle(text, lebarMaks, failedTexts)

    private suspend fun translateBatch(items: List<Pair<String, Int?>>, failedTexts: MutableList<String>? = null): List<String> =
        translationEngine.translateBatch(items, failedTexts)

    // Parser target dipisahkan dari Activity agar dapat digunakan worker layanan.
    private val targetCollector by lazy { RpgmTargetCollector() }

    private fun kumpulkanSemuaTarget(filename: String, data: JsonElement): List<RpgmTargetCollector.Target> =
        targetCollector.collect(filename, data, lebarWajah, lebarPolos) { teks, lebar ->
            bungkusBarisPintar(teks, lebar)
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
        stopFlag = false
        isRunning = true
        runtimeState.updateProgress(0, 0, "Menyiapkan penerjemahan JSON...")
        statusText.text = "Menyiapkan penerjemahan JSON..."
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, TranslationKeepAliveService::class.java).apply {
                    action = TranslationKeepAliveService.ACTION_START_JSON
                }
            )
            log("[SERVICE] Permintaan penerjemahan JSON dikirim ke foreground service.")
        } catch (e: Exception) {
            isRunning = false
            log("[ERROR] Gagal memulai layanan penerjemahan: ${e.message}")
            showTaskPopup("Translate tidak dapat dimulai", e.message ?: "Layanan latar tidak dapat dijalankan.")
        }
    }

    private suspend fun prosesTranslate() {
        withContext(Dispatchers.IO) {
            prosesTranslateIo()
        }
    }

    // JSON worker sudah bebas dari Activity; tahap berikutnya memindahkan pemilik job ke Service.
    private val jsonTranslationWorker by lazy {
        JsonTranslationWorker(
            context = applicationContext,
            storage = projectStorage,
            engine = translationEngine,
            collector = targetCollector,
            gson = gson,
            manualFailures = manualFailureStore,
            contextHistory = konteks,
            stopRequested = { stopFlag },
            onLog = ::log,
            onProgress = ::setProgress,
            onComplete = {
                showTaskPopup(
                    "Semua tugas selesai",
                    "Seluruh proses translate telah selesai. Periksa folder hasil untuk melihat file terjemahan."
                )
            },
            modelName = { MODELS[modelIndex] },
            faceWidth = lebarWajah,
            plainWidth = lebarPolos,
            batchSize = UKURAN_BATCH,
            contextLimit = JUMLAH_KONTEKS
        )
    }

    private suspend fun prosesTranslateIo() {
        jsonTranslationWorker.run()
    }

    private fun writeJsonToHasil(folder: DocumentFile, name: String, data: JsonElement) {
        projectStorage.writeVerifiedReplace(folder, name, gson.toJson(data).toByteArray(Charsets.UTF_8))
    }

    private fun tulisTeksCheckpointAman(folder: DocumentFile, name: String, value: String): Boolean {
        val saved = projectStorage.writeCheckpointIndex(folder, name, value)
        if (saved) log("[CHECKPOINT] Indeks $name tersimpan dan terverifikasi: $value.")
        else log("[CHECKPOINT] Gagal menyimpan atau memverifikasi indeks $name; checkpoint sebelumnya dipertahankan bila memungkinkan.")
        return saved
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

    // ===================== CEK MANUAL =====================
    private fun mulaiCekManual() {
        if (isRunning) {
            Toast.makeText(this, "Tunggu proses lain selesai", Toast.LENGTH_SHORT).show()
            return
        }
        if (projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        scope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    val root = getProjectRoot()
                        ?: throw IllegalStateException("Folder proyek tidak tersedia.")
                    val manual = readTextFile("manual.txt")
                        ?: throw IllegalStateException("manual.txt tidak ditemukan di folder utama proyek.")
                    if (manual.isBlank()) throw IllegalStateException("manual.txt masih kosong.")
                    if (kamus.isEmpty() || namaKarakter.isEmpty()) loadKeysAndKamus()
                    val report = ManualReportChecker.createReport(
                        manual,
                        dictionaryKeys = kamus.keys.toSet(),
                        characterNames = namaKarakter.toSet()
                    )
                    if (!writeTextFile(root, "cek_manual.txt", report)) {
                        throw IllegalStateException("cek_manual.txt gagal ditulis atau verifikasi isi gagal.")
                    }
                    ManualReportChecker.parse(manual).size
                }
                log("[MANUAL CHECK] Pemeriksaan selesai. Total entri: $count. Laporan: cek_manual.txt")
                showTaskPopup(
                    "Pemeriksaan manual.txt selesai",
                    "Laporan cek_manual.txt sudah dibuat di folder utama proyek. File manual.txt dan file hasil game tidak diubah."
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[MANUAL CHECK ERROR] $detail")
                showTaskPopup("Pemeriksaan manual.txt gagal", detail)
            } finally {
                isRunning = false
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
        val content = projectStorage.readText(file)
        if (content == null && logErrors) {
            log("[!] Gagal membaca ${file.name ?: "file"} atau ukuran melebihi batas 32 MB.")
        }
        return content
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

    private data class PluginJsCandidate(
        val key: String,
        val value: String,
        val sourceLine: String,
        val recommended: Boolean
    )

    private fun tampilkanPilihanPluginJs(pluginName: String, candidates: List<PluginJsCandidate>, sourceHash: String) {
        if (candidates.isEmpty()) {
            log("[JS] Tidak ada kandidat teks yang memenuhi filter dasar.")
            showTaskPopup("Ekstraksi plugin JS", "Tidak ditemukan string yang dapat ditinjau.")
            return
        }
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 12, 20, 8) }
        container.addView(TextView(this).apply {
            text = "Centang awal diberikan hanya pada kalimat yang kemungkinan merupakan teks tampilan pemain. Nama perintah, kunci internal, dan string konfigurasi dibiarkan tidak dicentang. Periksa setiap pilihan sebelum menyimpan."
            textSize = 13f
        })
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val checks = candidates.map { candidate ->
            CheckBox(this).apply {
                text = "${candidate.key}  •  ${candidate.value}\nLokasi: ${candidate.sourceLine.take(150)}"
                textSize = 12f
                setPadding(0, 6, 0, 6)
                isChecked = candidate.recommended
            }.also { list.addView(it) }
        }
        scroll.addView(list)
        controls.addView(Button(this).apply {
            text = "Pilih semua"
            isAllCaps = false
            setOnClickListener { checks.forEach { it.isChecked = true } }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(Button(this).apply {
            text = "Kosongkan"
            isAllCaps = false
            setOnClickListener { checks.forEach { it.isChecked = false } }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(controls)
        container.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.52f).toInt()
        ))
        val dialog = AlertDialog.Builder(this)
            .setTitle("Tinjau teks plugin (${candidates.size} kandidat)")
            .setView(container)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Simpan pilihan", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selectedCount = checks.count { it.isChecked }
                // Keep every candidate and its original TX index. SKIP_TX_ entries are
                // ignored by translation/import, so unchecked strings remain unchanged.
                val report = candidates.mapIndexed { index, candidate ->
                    val key = if (checks[index].isChecked) candidate.key else "SKIP_${candidate.key}"
                    "$key ||| ${candidate.value}"
                }.joinToString("\n")
                scope.launch {
                    val saved = withContext(Dispatchers.IO) { val root = getProjectRoot(); root != null && writeTextFile(root, "teks_plugin.txt", report) && readTextFile("teks_plugin.txt") == report && writeTextFile(root, "teks_plugin_source.sha256", sourceHash) && readTextFile("teks_plugin_source.sha256") == sourceHash }
                    if (saved) {
                        log("[JS] Tinjauan selesai: $selectedCount/${candidates.size} teks dipilih dari $pluginName. TX_ terpilih akan diterjemahkan; SKIP_TX_ tetap asli.")
                        showTaskPopup("Ekstraksi plugin selesai", "$selectedCount dari ${candidates.size} teks dipilih. Hanya yang dicentang diterjemahkan; lainnya tetap dipertahankan.")
                    } else {
                        showTaskPopup("Ekstraksi plugin gagal", "teks_plugin.txt gagal disimpan.")
                    }
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun sha256PluginSource(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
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
                val extracted = withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: throw IllegalStateException("Folder proyek tidak tersedia.")
                    val files = mutableListOf<DocumentFile>()
                    semuaFile(root, files)
                    // Indeks mencakup semua literal non-komentar agar TX_ tetap cocok saat impor.
                    val plugin = files.firstOrNull { it.name == "CNTL_TranslationOverride.js" }
                        ?: throw IllegalStateException("CNTL_TranslationOverride.js tidak ditemukan.")
                    if (plugin.length() > 4_000_000L) throw IllegalStateException("File plugin terlalu besar (maksimal 4 MB) untuk ekstraksi aman.")
                    val source = bacaFile(plugin) ?: throw IllegalStateException("Plugin tidak dapat dibaca.")
                    val literal = Regex("""(["'])(.*?)(?<!\\)\1""")
                    val candidates = mutableListOf<PluginJsCandidate>()
                    var stringIndex = 0
                    source.lineSequence().forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) return@forEach
                        literal.findAll(line).forEach { match ->
                            val index = stringIndex++
                            val value = match.groupValues[2].trim()
                            if (value.length >= 3 && Regex("[A-Za-z]{2}").containsMatchIn(value) &&
                                value !in setOf("use strict", "true", "false", "undefined", "function", "return", "this", "null", "NaN") &&
                                !value.startsWith("img/") && !value.startsWith("audio/")) {
                                val sentenceLike = value.contains(' ') &&
                                    !Regex("^[A-Za-z][A-Za-z0-9_]*$").matches(value) &&
                                    (value.any { it in ".?!,:;" } || value.split(Regex("\\s+")).size >= 3)
                                val commandLike = Regex("^[A-Za-z][A-Za-z0-9_]*$").matches(value) ||
                                    value.contains('_') && !value.contains(' ')
                                candidates.add(PluginJsCandidate(
                                    "TX_${index.toString().padStart(4, '0')}",
                                    value,
                                    line.trim(),
                                    recommended = sentenceLike && !commandLike
                                ))
                            }
                        }
                    }
                    Triple(plugin.name.orEmpty(), candidates, sha256PluginSource(source))
                }
                tampilkanPilihanPluginJs(extracted.first, extracted.second, extracted.third)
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
        val labels = hasil.map { "${it.path} • baris ${it.baris}\n${it.cuplikan}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Hasil pencarian (${hasil.size})")
            .setItems(labels) { _, which ->
                val item = hasil[which]
                AlertDialog.Builder(this)
                    .setTitle("Lokasi teks ditemukan")
                    .setMessage("File: ${item.path}\nBaris: ${item.baris}\n\n${item.cuplikan}")
                    .setNegativeButton("Tutup", null)
                    .setNeutralButton("Salin lokasi") { _, _ ->
                        val lokasi = "${item.path} | baris ${item.baris}"
                        val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Lokasi temuan RPGM", lokasi))
                        Toast.makeText(this, "Lokasi file dan nomor baris disalin.", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Buka eksternal") { _, _ ->
                        try {
                            val mime = when (item.file.name?.substringAfterLast('.', "")?.lowercase()) {
                                "json" -> "application/json"
                                "js" -> "text/javascript"
                                "csv" -> "text/csv"
                                "html" -> "text/html"
                                else -> "*/*"
                            }
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(item.file.uri, mime)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(intent, "Pilih aplikasi untuk membuka ${item.file.name}"))
                        } catch (e: Exception) {
                            Toast.makeText(this, "Tidak ada aplikasi yang dapat membuka file ini: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setPositiveButton("Lihat baris") { _, _ -> tampilkanKonteksBaris(item) }
                    .show()
            }
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun tampilkanKonteksBaris(item: HasilCariTeks) {
        scope.launch {
            val content = withContext(Dispatchers.IO) { bacaFilePencarian(item.file) }
            if (content == null) {
                showTaskPopup("File tidak dapat dibaca", "Tidak dapat membuka isi ${item.path}. File mungkin berubah, tidak memiliki izin baca, atau melebihi batas aman 4 MB.")
                return@launch
            }
            val lines = content.split("\n")
            val target = (item.baris - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
            val start = (target - 10).coerceAtLeast(0)
            val end = (target + 10).coerceAtMost(lines.lastIndex)
            val display = (start..end).joinToString("\n") { index ->
                val marker = if (index == target) " >>> " else "     "
                "$marker${index + 1}: ${lines[index].trimEnd().take(500)}"
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("${item.path} • baris ${item.baris}")
                .setMessage(display)
                .setPositiveButton("Mengerti", null)
                .show()
        }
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
                        hasil.joinToString("\n") { "${it.path} | baris ${it.baris} | ${it.cuplikan}" }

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

    private fun gameFolder(name: String): DocumentFile? = projectStorage.gameFolder(name)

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


    private val manualFailureStore by lazy {
        ManualFailureStore(projectStorage) { message -> log(message) }
    }

    private fun catatManualGagal(filename: String, texts: List<String>): Boolean =
        manualFailureStore.append(filename, texts)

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
        val options = arrayOf("Otomatis (Gemini AI → Google Translate)", "Gemini AI", "Google Translate (tanpa API key)", "DeepL API Free", "DeepL API Pro")
        val currentProvider = manualPrefs().getString("provider", "auto") ?: "auto"
        val selected = when (currentProvider) {
            "gemini" -> 1; "google" -> 2; "deepl_free" -> 3; "deepl_pro" -> 4; else -> 0
        }
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24) }
        val providerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, options)
            setSelection(selected)
        }
        layout.addView(TextView(this).apply { text = "Mesin penerjemah"; textSize = 14f })
        layout.addView(providerSpinner)
        layout.addView(TextView(this).apply {
            text = "DeepL API key (hanya diperlukan untuk pilihan DeepL; disimpan lokal di perangkat)"
            textSize = 13f; setPadding(0, 16, 0, 4)
        })
        val keyInput = EditText(this).apply {
            hint = "API key DeepL (kosongkan jika tidak memakai DeepL)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(manualPrefs().getString("deepl_key", "") ?: "")
        }
        layout.addView(keyInput)
        AlertDialog.Builder(this).setTitle("Pengaturan Penerjemah Manual").setView(layout)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Simpan") { _, _ ->
                val provider = when (providerSpinner.selectedItemPosition) {
                    1 -> "gemini"; 2 -> "google"; 3 -> "deepl_free"; 4 -> "deepl_pro"; else -> "auto"
                }
                val key = keyInput.text?.toString()?.trim().orEmpty()
                if (provider.startsWith("deepl") && key.isBlank()) {
                    Toast.makeText(this, "API key DeepL wajib diisi untuk pilihan DeepL.", Toast.LENGTH_LONG).show()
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

    // Google Translate GTX adalah endpoint tidak resmi; batasi retry saat diblokir.
    private suspend fun googleTranslateManual(text: String): String? {
        return withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            if (now < googleGtxBlockedUntilMs) {
                val seconds = ((googleGtxBlockedUntilMs - now) / 1000L).coerceAtLeast(1L)
                log("[MANUAL/GOOGLE] Endpoint sedang cooldown sekitar $seconds detik; tidak mengirim permintaan baru.")
                return@withContext null
            }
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
            for (attempt in 1..3) {
                if (stopFlag) return@withContext null
                var httpCode = -1
                val translated = try {
                    client.newCall(request).execute().use { response ->
                        httpCode = response.code
                        val body = response.body?.string().orEmpty()
                        if (response.code != 200) null
                        else {
                            if (!body.trimStart().startsWith("[")) {
                                log("[MANUAL/GOOGLE] Respons bukan JSON yang dikenali; hasil tidak akan disimpan.")
                                return@use null
                            }
                            val data = JSONArray(body)
                            val segments = data.optJSONArray(0) ?: return@use null
                            val joined = buildString {
                                for (i in 0 until segments.length()) {
                                    val segment = segments.optJSONArray(i)
                                    if (segment != null) append(segment.optString(0, ""))
                                }
                            }
                            joined.takeIf { it.isNotBlank() }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("[MANUAL/GOOGLE] Respons/koneksi gagal: ${e.message ?: "tidak diketahui"} (percobaan $attempt/3)")
                    null
                }
                if (!translated.isNullOrBlank()) return@withContext translated
                if (stopFlag) return@withContext null
                when {
                    httpCode == 429 -> {
                        googleGtxBlockedUntilMs = System.currentTimeMillis() + 5 * 60_000L
                        log("[MANUAL/GOOGLE] HTTP 429: Google membatasi permintaan. GTX dijeda 5 menit; pindah ke DeepL atau coba lagi nanti.")
                        return@withContext null
                    }
                    httpCode == 403 -> {
                        googleGtxBlockedUntilMs = System.currentTimeMillis() + 10 * 60_000L
                        log("[MANUAL/GOOGLE] HTTP 403: akses GTX ditolak. GTX dijeda 10 menit; periksa jaringan atau gunakan penyedia lain.")
                        return@withContext null
                    }
                    httpCode in 500..599 || httpCode == 408 -> {
                        if (attempt < 3) {
                            val waitMs = 5_000L * (1L shl (attempt - 1))
                            log("[MANUAL/GOOGLE] Server sementara bermasalah (HTTP $httpCode); mencoba lagi dalam ${waitMs / 1000} detik.")
                            delay(waitMs)
                        }
                    }
                    httpCode >= 0 -> {
                        log("[MANUAL/GOOGLE] HTTP $httpCode; GTX tidak menghasilkan terjemahan yang valid.")
                        return@withContext null
                    }
                    else -> if (attempt < 3) delay(5_000L * attempt)
                }
            }
            null
        }
    }

    private suspend fun geminiTranslateManual(text: String): String? {
        if (apiKeys.isEmpty()) {
            withContext(Dispatchers.IO) { loadKeysAndKamus() }
        }
        if (apiKeys.isEmpty()) {
            log("[MANUAL/GEMINI] api_keys.txt tidak ditemukan atau tidak berisi API key.")
            return null
        }
        val prompt = """
            Terjemahkan teks game berikut ke bahasa Indonesia yang alami dan sesuai konteks permainan.
            Pertahankan seluruh kode RPG Maker dan token [[KODE_angka]] persis seperti aslinya.
            Jangan menambah penjelasan, catatan, tanda kutip, atau teks lain.
            Balas hanya dengan hasil terjemahan.

            $text
        """.trimIndent()
        val result = translationEngine.panggilGemini(prompt)
        if (result.isNullOrBlank()) {
            log("[MANUAL/GEMINI] Gemini tidak menghasilkan terjemahan.")
            return null
        }
        return result
    }

    private suspend fun translateManualSafely(source: String): String? {
        val original = source.trim()
        if (original.isEmpty()) return ""
        kamus[original]?.let { return it }
        kamus.entries.firstOrNull { it.key.equals(original, ignoreCase = true) }?.let { return it.value }
        if (namaKarakter.any { it.equals(original, ignoreCase = true) }) return source

        val (protected, tokens) = amankanKode(source)
        val provider = manualPrefs().getString("provider", "auto") ?: "auto"
        val translated = when (provider) {
            "gemini" -> geminiTranslateManual(protected)
            "google" -> googleTranslateManual(protected)
            "deepl_free", "deepl_pro" -> {
                // DeepL adalah tambahan Android; GTX tetap menjadi cadangan jika DeepL gagal.
                val deepLResult = deeplTranslateManual(protected)
                if (!deepLResult.isNullOrBlank() || stopFlag) deepLResult
                else {
                    log("[MANUAL] DeepL tidak menghasilkan terjemahan; mencoba Google Translate sebagai cadangan.")
                    googleTranslateManual(protected)
                }
            }
            else -> {
                // Sama seperti mode Otomatis Python v2.9: Gemini dahulu, lalu Google GTX.
                val geminiResult = geminiTranslateManual(protected)
                if (!geminiResult.isNullOrBlank() || stopFlag) geminiResult
                else {
                    log("[MANUAL] Gemini tidak menghasilkan terjemahan; beralih ke Google Translate.")
                    googleTranslateManual(protected)
                }
            }
        } ?: return null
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
                if (apiKeys.isEmpty() || kamus.isEmpty() || namaKarakter.isEmpty()) loadKeysAndKamus()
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
                val providerLabel = when (manualPrefs().getString("provider", "auto")) {
                    "gemini" -> "Gemini AI"
                    "google" -> "Google Translate GTX"
                    "deepl_free" -> "DeepL API Free (cadangan Google GTX)"
                    "deepl_pro" -> "DeepL API Pro (cadangan Google GTX)"
                    else -> "Otomatis (Gemini AI → Google GTX)"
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
                    val map = PluginJsTranslationCodec.parseSelected(txt)
                    if (map.isEmpty()) {
                        log("[JS] Tidak ada teks terpilih untuk diimpor. File plugin tetap tidak diubah.")
                        return@withContext
                    }
                    if (plugin.length() > 4_000_000L) {
                        throw IllegalStateException("File plugin terlalu besar (maksimal 4 MB) untuk impor aman.")
                    }
                    val original = bacaFile(plugin) ?: throw IllegalStateException("Plugin asli tidak dapat dibaca.")
                    val expectedSourceHash = readTextFile("teks_plugin_source.sha256")?.trim()
                        ?: throw IllegalStateException("Sidik sumber ekstraksi tidak ditemukan. Ekstrak dan tinjau ulang plugin sebelum impor.")
                    if (sha256PluginSource(original) != expectedSourceHash) {
                        throw IllegalStateException("Plugin berubah sejak ekstraksi. Impor dibatalkan agar teks tidak tertukar. Ekstrak ulang dan tinjau kembali pilihan.")
                    }
                    // SHA-256 checks exact source identity; key check is retained as a second guard.
                    val availableKeys = PluginJsTranslationCodec.availableKeys(original)
                    val missingKeys = map.keys.filterNot { it in availableKeys }
                    if (missingKeys.isNotEmpty()) {
                        throw IllegalStateException(
                            "Indeks TX tidak cocok dengan plugin. Impor dibatalkan dan file asli tidak diubah."
                        )
                    }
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

                    val updated = PluginJsTranslationCodec.apply(original, map)
                    // Tulis melalui staging + read-back + rename. Jika provider SAF
                    // menolak pemasangan atau verifikasi gagal, ProjectStorage mencoba
                    // memulihkan file lama; backup manual di atas tetap dipertahankan.
                    val parent = plugin.parentFile
                        ?: throw IllegalStateException("Folder induk plugin tidak tersedia.")
                    try {
                        ProjectStorage(applicationContext).writeVerifiedReplace(
                            parent,
                            plugin.name ?: throw IllegalStateException("Nama file plugin tidak tersedia."),
                            updated.toByteArray(Charsets.UTF_8)
                        )
                    } catch (writeError: Exception) {
                        val current = parent.findFile(plugin.name.orEmpty())
                        val currentText = current?.let { bacaFile(it) }
                        if (currentText != original) {
                            throw IllegalStateException(
                                "Penulisan plugin gagal dan file aktif belum dapat dipastikan pulih. " +
                                    "Backup manual tetap tersedia: $backupName. Detail: ${writeError.message}"
                            )
                        }
                        throw IllegalStateException(
                            "Impor dibatalkan; file asli tetap utuh. Backup manual: $backupName. " +
                                "Detail: ${writeError.message}"
                        )
                    }
                    val installed = parent.findFile(plugin.name.orEmpty())
                    if (installed == null || bacaFile(installed) != updated) {
                        throw IllegalStateException(
                            "Verifikasi akhir impor gagal. File asli/backup aman bila provider mendukung pemulihan. " +
                                "Periksa backup manual: $backupName."
                        )
                    }
                    log("[JS] Impor selesai dan diverifikasi. Backup manual: $backupName")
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

    private data class CsvSearchHit(
        val key: String,
        val original: String,
        val translated: String,
        val rowIndex: Int
    )

    private fun dialogCariEditCsv() {
        if (isRunning) {
            Toast.makeText(this, "Tunggu proses lain selesai", Toast.LENGTH_SHORT).show()
            return
        }
        val input = android.widget.EditText(this).apply {
            hint = "Masukkan kata atau kalimat yang dicari"
            setSingleLine(true)
            setPadding(32, 20, 32, 20)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Cari terjemahan CSV")
            .setMessage("Pencarian dilakukan pada game_messages.csv dan hasil terjemahannya.")
            .setView(input)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Cari", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val query = input.text.toString().trim()
                if (query.isBlank()) {
                    input.error = "Masukkan teks pencarian"
                    return@setOnClickListener
                }
                dialog.dismiss()
                cariHasilCsv(query)
            }
        }
        dialog.show()
    }

    private fun cariHasilCsv(query: String) {
        if (projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch {
            try {
                val hits = withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: throw IllegalStateException("Folder proyek tidak tersedia.")
                    val source = root.findFile("game_messages.csv")
                        ?: throw IllegalStateException("game_messages.csv tidak ditemukan di folder proyek.")
                    val result = root.findFile("hasil_csv")?.findFile("game_messages.csv")
                        ?: throw IllegalStateException("Hasil CSV belum tersedia. Jalankan Translate CSV terlebih dahulu sebelum mencari atau mengedit terjemahan.")
                    val sourceText = bacaFile(source) ?: throw IllegalStateException("CSV asli tidak terbaca.")
                    val originalRows = parseCsv(sourceText.removePrefix("\uFEFF"))
                    if (originalRows.isEmpty()) throw IllegalStateException("CSV asli kosong.")
                    val column = originalRows[0].indexOfFirst { it.trim().equals("en", ignoreCase = true) }
                    if (column < 0) throw IllegalStateException("Kolom en tidak ditemukan.")
                    val translatedText = bacaFile(result) ?: throw IllegalStateException("Hasil CSV tidak terbaca.")
                    val translatedRows = parseCsv(translatedText.removePrefix("\uFEFF"))
                    if (translatedRows.size != originalRows.size) {
                        throw IllegalStateException("Jumlah baris CSV asli dan hasil berbeda. Penyuntingan dibatalkan.")
                    }
                    val needle = query.lowercase(java.util.Locale.ROOT)
                    val found = mutableListOf<CsvSearchHit>()
                    for (index in 1 until originalRows.size) {
                        val originalRow = originalRows[index]
                        val original = originalRow.getOrNull(column) ?: continue
                        val translated = translatedRows.getOrNull(index)?.getOrNull(column)
                        if (listOfNotNull(original, translated).joinToString("\n")
                                .lowercase(java.util.Locale.ROOT).contains(needle)) {
                            val key = originalRow.getOrNull(3)?.takeIf { it.isNotBlank() } ?: "Baris " + (index + 1)
                            found.add(CsvSearchHit(key, original, translated.orEmpty(), index))
                            if (found.size >= 200) break
                        }
                    }
                    found
                }
                if (hits.isEmpty()) {
                    showTaskPopup("Pencarian CSV", "Tidak ditemukan teks yang cocok dengan: " + query)
                    return@launch
                }
                val labels = hits.map { hit ->
                    "[" + hit.key + "] " + (hit.translated.ifBlank { hit.original })
                        .replace('\n', ' ').take(110)
                }.toTypedArray()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Hasil pencarian CSV (" + hits.size + ")")
                    .setItems(labels) { _, which -> dialogEditHasilCsv(hits[which]) }
                    .setNegativeButton("Tutup", null)
                    .show()
                log("[CSV] Pencarian '" + query + "': " + hits.size + " hasil (maksimal 200).")
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[CSV SEARCH ERROR] " + detail)
                showTaskPopup("Pencarian CSV gagal", detail)
            }
        }
    }

    private fun dialogEditHasilCsv(hit: CsvSearchHit) {
        val editor = android.widget.EditText(this).apply {
            setText(hit.translated)
            minLines = 4
            maxLines = 10
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setPadding(28, 20, 28, 20)
        }
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(24, 8, 24, 0)
            addView(android.widget.TextView(this@MainActivity).apply {
                text = "Kunci: " + hit.key + "\nTeks asli:\n" + hit.original
                textSize = 13f
                setPadding(4, 4, 4, 12)
            })
            addView(editor, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Edit terjemahan CSV")
            .setView(panel)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Simpan", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val translated = editor.text.toString()
                val originalCodes = POLA_KODE_RPGM.findAll(hit.original).map { it.value }.sorted().toList()
                val editedCodes = POLA_KODE_RPGM.findAll(translated).map { it.value }.sorted().toList()
                if (originalCodes != editedCodes) {
                    AlertDialog.Builder(this)
                        .setTitle("Kode RPG Maker berubah")
                        .setMessage("Kode seperti \\C[1], \\N[2], atau kode lain berbeda dari teks asli. Tetap simpan?")
                        .setNegativeButton("Periksa lagi", null)
                        .setPositiveButton("Tetap simpan") { _, _ -> simpanEditCsv(hit, translated) }
                        .show()
                } else {
                    simpanEditCsv(hit, translated)
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun simpanEditCsv(hit: CsvSearchHit, translated: String) {
        if (isRunning) {
            Toast.makeText(this, "Tunggu proses lain selesai", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        startTranslationKeepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = getProjectRoot() ?: throw IllegalStateException("Folder proyek tidak tersedia.")
                    val originalFile = root.findFile("game_messages.csv")
                        ?: throw IllegalStateException("game_messages.csv tidak ditemukan.")
                    val outputFolder = root.findFile("hasil_csv")
                        ?: throw IllegalStateException("Folder hasil_csv belum tersedia. Jalankan Translate CSV terlebih dahulu.")
                    val outputFile = outputFolder.findFile("game_messages.csv")
                        ?: throw IllegalStateException("hasil_csv/game_messages.csv belum tersedia.")
                    val originalRows = parseCsv((bacaFile(originalFile)
                        ?: throw IllegalStateException("CSV asli tidak terbaca.")).removePrefix("\uFEFF"))
                    val resultRows = parseCsv((bacaFile(outputFile)
                        ?: throw IllegalStateException("Hasil CSV tidak terbaca.")).removePrefix("\uFEFF"))
                        .map { it.toMutableList() }.toMutableList()
                    if (originalRows.isEmpty() || resultRows.size != originalRows.size) {
                        throw IllegalStateException("Jumlah baris CSV asli dan hasil berbeda. File tidak diubah.")
                    }
                    val column = originalRows[0].indexOfFirst { it.trim().equals("en", ignoreCase = true) }
                    if (column < 0) throw IllegalStateException("Kolom en tidak ditemukan.")
                    if (originalRows.getOrNull(hit.rowIndex)?.getOrNull(column) != hit.original) {
                        throw IllegalStateException("CSV asli berubah sejak pencarian. Silakan cari ulang; hasil tidak disimpan.")
                    }
                    var updated = 0
                    for (index in 1 until originalRows.size) {
                        if (originalRows[index].getOrNull(column) == hit.original) {
                            val mutableRow = resultRows[index].toMutableList()
                            while (mutableRow.size <= column) mutableRow.add("")
                            mutableRow[column] = translated
                            resultRows[index] = mutableRow
                            updated++
                        }
                    }
                    if (updated == 0) throw IllegalStateException("Baris yang dipilih tidak ditemukan.")
                    if (!writeTextFile(outputFolder, "game_messages.csv", encodeCsv(resultRows))) {
                        throw IllegalStateException("Gagal menyimpan/verifikasi hasil CSV.")
                    }
                    var cacheSaved = true
                    try {
                        val cacheFile = root.findFile("cache_csv_android.json")
                        val cacheText = cacheFile?.let { bacaFile(it) }
                        val cache = if (cacheText.isNullOrBlank()) com.google.gson.JsonObject()
                            else com.google.gson.JsonParser.parseString(cacheText).asJsonObject
                        cache.addProperty(hit.original, translated)
                        cacheSaved = writeTextFile(root, "cache_csv_android.json", gson.toJson(cache))
                    } catch (cacheError: Exception) {
                        cacheSaved = false
                        log("[CSV] Hasil sudah tersimpan, tetapi cache_csv_android.json gagal diperbarui: " + cacheError.message)
                    }
                    if (!cacheSaved) {
                        log("[CSV WARNING] Hasil CSV tersimpan dan terverifikasi; cache belum diperbarui.")
                    } else {
                        log("[CSV] Perubahan untuk '" + hit.key + "' tersimpan dan terverifikasi pada " + updated + " baris; cache diperbarui.")
                    }
                }
                showTaskPopup("Edit CSV selesai", "Terjemahan berhasil disimpan. Klik Pasang CSV ke Game jika ingin menerapkannya ke game.")
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                log("[CSV EDIT ERROR] " + detail)
                showTaskPopup("Penyimpanan edit CSV gagal", detail)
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
        if (isRunning) {
            Toast.makeText(this, "Sedang ada proses penerjemahan", Toast.LENGTH_SHORT).show()
            return
        }
        if (projectUri == null) {
            Toast.makeText(this, "Pilih Folder Proyek dulu", Toast.LENGTH_SHORT).show()
            return
        }
        stopFlag = false
        isRunning = true
        runtimeState.updateProgress(0, 0, "Menyiapkan penerjemahan CSV...")
        statusText.text = "Menyiapkan penerjemahan CSV..."
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, TranslationKeepAliveService::class.java).apply {
                    action = TranslationKeepAliveService.ACTION_START_CSV
                }
            )
            log("[SERVICE] Permintaan penerjemahan CSV dikirim ke foreground service.")
        } catch (e: Exception) {
            isRunning = false
            log("[CSV ERROR] Gagal memulai layanan penerjemahan: ${e.message}")
            showTaskPopup("Translate CSV tidak dapat dimulai", e.message ?: "Layanan latar tidak dapat dijalankan.")
        }
    }

    override fun onDestroy() {
        if (translationReceiverRegistered) {
            runCatching { unregisterReceiver(translationEventReceiver) }
            translationReceiverRegistered = false
        }
        super.onDestroy()
        scope.cancel()
    }
}
