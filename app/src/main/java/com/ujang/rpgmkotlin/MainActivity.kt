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
    private val POLA_DIALOG_SCRIPT = Regex("^([\\s]*" + Regex.escape("$") + "gameVariables\\.setValue\\(\\s*21\\s*,\\s*)([\"'])((?:\\\\.|(?!\\2).)*)\\2(\\s*\\)\\s*;?\\s*)$")

    // ===================== STATE =====================
    private var projectUri: Uri? = null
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
    private var isRunning = false
    private var stopFlag = false

    // ===================== SAF =====================
    private val openTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            projectUri = uri
            log("Folder proyek dipilih: $uri")
            loadKeysAndKamus()
            statusText.text = "Folder siap"
        }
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
        root.addView(btnPilihFolder)

        val tabs = TabLayout(this).apply {
            tabMode = TabLayout.MODE_SCROLLABLE
            setBackgroundColor(0xFFE8EAF6.toInt())
        }
        listOf("Translate JSON", "Pengisi manual.txt", "Scan & Plugin JS", "Teks Tersisa", "Translate CSV", "Cari Teks").forEach {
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
        action(jsonPage, "Pasang manual.txt ke hasil") { mulaiPasangManual() }

        // Tab 2 — manual.txt
        val manualPage = makePage()
        description(manualPage, "Kelola terjemahan manual. File manual.txt dibaca dari folder utama proyek. Pengisian otomatis dan penyamaan baris gagal akan ditambahkan pada tahap porting modul manual.")
        action(manualPage, "Pasang Isi manual.txt") { mulaiPasangManual() }
        action(manualPage, "Buka petunjuk format manual.txt") {
            AlertDialog.Builder(this).setTitle("Format manual.txt")
                .setMessage("Setiap entri menggunakan format:\n### nomor | nama_file.json\nASLI: teks asli\nARTI: hasil terjemahan\n\nSimpan manual.txt di folder utama proyek, lalu tekan Pasang Isi manual.txt.")
                .setPositiveButton("Mengerti", null).show()
        }

        // Tab 3 — Plugin JS
        val jsPage = makePage()
        description(jsPage, "Pindai teks Inggris dan ekstrak string dari plugin JavaScript. Hasil ekstraksi disimpan sebagai teks_plugin.txt. Impor kembali dengan backup otomatis akan dilengkapi pada tahap berikutnya.")
        action(jsPage, "Scan Sisa Inggris") { mulaiScanSisa() }
        action(jsPage, "Ekstrak Plugin JS → teks_plugin.txt") { mulaiEkstrakPluginJs() }

        // Tab 4 — Teks tersisa
        val sisaPage = makePage()
        description(sisaPage, "Pemeriksaan teks yang belum diterjemahkan di file game. Hasil scan disimpan sebagai laporan_scan_android.txt.")
        action(sisaPage, "Scan Sisa Teks Inggris") { mulaiScanSisa() }
        action(sisaPage, "Terjemahkan Misi + Naskah .sl") { mulaiTerjemahTeksTersisa() }
        action(sisaPage, "Cari Teks di Seluruh Proyek") { dialogCariTeks() }

        // Tab 5 — CSV
        val csvPage = makePage()
        description(csvPage, "Modul CSV untuk menerjemahkan file tabel game akan memakai mesin terjemahan dan perlindungan teks yang sama. Modul ini belum diaktifkan agar data CSV asli tidak berubah sebelum parser dan backup selesai diuji.")
        action(csvPage, "Pilih folder proyek") { openTreeLauncher.launch(null) }

        // Tab 6 — Cari teks
        val cariPage = makePage()
        description(cariPage, "Cari kata atau kalimat pada file JSON, JS, CSV, TXT, dan HTML. Hasil disimpan ke hasil_pencarian.txt.")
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
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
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
            textSize = 11f
            setPadding(8)
            setBackgroundColor(0xFF1E1E1E.toInt())
            setTextColor(0xFFEEEEEE.toInt())
        }
        val logScroll = ScrollView(this).apply {
            addView(logBox)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 150
            )
        }
        root.addView(logScroll)
        setContentView(root)

        log("=== RPG Maker MV/MZ All-in-One Suite v2.7 Android ===")
        log("Pilih tab modul, pilih folder game, lalu jalankan tombol proses.")
        log("Modul Pengganti Font tidak disertakan sesuai spesifikasi.")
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
        return contentResolver.openInputStream(file.uri)?.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
        }
    }

    private fun writeTextFile(folder: DocumentFile?, name: String, content: String): Boolean {
        if (folder == null) return false
        val file = folder.findFile(name) ?: folder.createFile("text/plain", name) ?: return false
        contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
        }
        return true
    }

    private fun log(msg: String) {
        runOnUiThread {
            logBox.append("${msg}\n")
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
        val dataFolder = findOrCreateFolder("data")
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

        val model = MODELS[modelIndex]
        val key = apiKeys[keyIndex]

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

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
            .url(url)
            .addHeader("x-goog-api-key", key)
            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    when (response.code) {
                        200 -> {
                            val body = response.body?.string() ?: return@use null
                            val json = JSONObject(body)
                            val candidates = json.optJSONArray("candidates") ?: return@use null
                            if (candidates.length() == 0) return@use null
                            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return@use null
                            val parts = content.optJSONArray("parts") ?: return@use null
                            val sb = StringBuilder()
                            for (i in 0 until parts.length()) {
                                val p = parts.getJSONObject(i)
                                if (!p.optBoolean("thought", false)) {
                                    sb.append(p.optString("text", ""))
                                }
                            }
                            delay(DELAY_MS)
                            sb.toString().ifBlank { null }
                        }
                        401, 403 -> {
                            log("[Key ${keyIndex + 1}] Error ${response.code}, ganti key...")
                            if (keyIndex + 1 < apiKeys.size) {
                                keyIndex++
                                return@use panggilGemini(prompt, modeJson) // retry
                            } else if (modelIndex + 1 < MODELS.size) {
                                modelIndex++
                                keyIndex = 0
                                log("[MODEL] Ganti ke ${MODELS[modelIndex]}")
                                return@use panggilGemini(prompt, modeJson)
                            }
                            null
                        }
                        429 -> {
                            log("[429] Limit, tunggu & ganti key...")
                            delay(20000)
                            if (keyIndex + 1 < apiKeys.size) {
                                keyIndex++
                                return@use panggilGemini(prompt, modeJson)
                            } else if (modelIndex + 1 < MODELS.size) {
                                modelIndex++
                                keyIndex = 0
                                return@use panggilGemini(prompt, modeJson)
                            }
                            null
                        }
                        else -> {
                            log("[!] HTTP ${response.code}")
                            null
                        }
                    }
                }
            } catch (e: Exception) {
                log("[!] Koneksi error: ${e.message}")
                null
            }
        }
    }

    private suspend fun translateSingle(text: String, lebarMaks: Int?): String {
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

        val mentah = panggilGemini(prompt) ?: return text

        if (!kodeLengkap(mentah, daftarKode)) {
            log("[!] Token kode hilang, pertahankan asli")
            return text
        }

        val pulih = pulihkanKode(mentah, daftarKode)
        return rapikanHasil(text, pulih, lebarMaks)
    }

    private suspend fun translateBatch(items: List<Pair<String, Int?>>): List<String> {
        if (items.isEmpty()) return emptyList()
        if (items.size == 1) return listOf(translateSingle(items[0].first, items[0].second))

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
            return items.map { translateSingle(it.first, it.second) }
        }

        return try {
            val hasilList: List<String> = gson.fromJson(mentah, object : TypeToken<List<String>>() {}.type)
            if (hasilList.size != items.size) {
                log("[INFO] Jumlah tidak cocok, bagi dua...")
                val mid = items.size / 2
                return translateBatch(items.subList(0, mid)) + translateBatch(items.subList(mid, items.size))
            }

            hasilList.mapIndexed { idx, h ->
                val (asli, lebar) = items[idx]
                val kode = petaKode[idx]
                if (kamus.containsKey(asli.trim()) || namaKarakter.contains(asli.trim())) {
                    kamus[asli.trim()] ?: asli
                } else if (!kodeLengkap(h, kode)) {
                    translateSingle(asli, lebar)
                } else {
                    rapikanHasil(asli, pulihkanKode(h, kode), lebar)
                }
            }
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
                355, 655 -> {
                    if (params.size() > 0 && params[0].isJsonPrimitive) {
                        val script = params[0].asString
                        val match = POLA_DIALOG_SCRIPT.matchEntire(script)
                        if (match != null) {
                            val raw = Regex("""\\(.)""").replace(match.groupValues[3]) {
                                if (it.groupValues[1] == "n") "\n" else it.groupValues[1]
                            }
                            targets.add(Target(raw, null) { result ->
                                val quote = match.groupValues[2]
                                val escaped = result.replace("\\", "\\\\")
                                    .replace(quote, "\\" + quote).replace("\n", "\\n")
                                val newParams = JsonArray()
                                newParams.add(match.groupValues[1] + quote + escaped + quote + match.groupValues[4])
                                for (k in 1 until params.size()) newParams.add(params[k])
                                cmd.add("parameters", newParams)
                            })
                        }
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
        if (apiKeys.isEmpty()) {
            Toast.makeText(this, "api_keys.txt kosong / tidak ditemukan", Toast.LENGTH_SHORT).show()
            return
        }

        isRunning = true
        stopFlag = false
        scope.launch {
            try {
                prosesTranslate()
            } catch (e: Exception) {
                log("[ERROR] ${e.message}")
            } finally {
                isRunning = false
                statusText.text = "Selesai / Dihentikan"
            }
        }
    }

    private suspend fun prosesTranslate() {
        val dataFolder = findOrCreateFolder("data") ?: run {
            log("[!] Folder data tidak ditemukan")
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
            val stateFile = ckptFolder.findFile("$name.state")
            val jsonText = (checkpoint?.let { bacaFile(it) } ?: bacaFile(file))
            if (jsonText.isNullOrBlank()) {
                log("[!] Gagal membaca $name")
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

            val mulaiDari = stateFile?.let { bacaFile(it)?.trim()?.toIntOrNull() } ?: 0
            var idx = mulaiDari.coerceIn(0, targets.size)
            log("[PROSES] $name | ${targets.size} teks | lanjut dari $idx")
            while (idx < targets.size) {
                if (stopFlag) break
                val end = min(idx + UKURAN_BATCH, targets.size)
                val batch = targets.subList(idx, end)
                val translated = translateBatch(batch.map { it.teks to it.lebar })
                batch.zip(translated).forEach { (target, result) ->
                    if (result.trim() == target.teks.trim() &&
                        target.teks.trim() !in kamus && target.teks.trim() !in namaKarakter &&
                        Regex("[A-Za-z]").containsMatchIn(POLA_KODE_RPGM.replace(target.teks, ""))) {
                        gagalManual.add(target.teks)
                    }
                    target.apply(result)
                }
                konteks.addAll(translated.filter { it.isNotBlank() })
                while (konteks.size > JUMLAH_KONTEKS) konteks.removeAt(0)
                idx = end

                // Simpan data dan indeks setiap batch agar aman jika aplikasi ditutup.
                writeJsonToHasil(ckptFolder, name, data)
                val state = ckptFolder.findFile("$name.state")
                    ?: ckptFolder.createFile("text/plain", "$name.state")
                state?.let { contentResolver.openOutputStream(it.uri, "wt")?.use { out ->
                    out.write(idx.toString().toByteArray(Charsets.UTF_8))
                } }
                setProgress(idx, targets.size, "$name • $idx/${targets.size}")
            }

            if (stopFlag) {
                log("[CHECKPOINT] $name tersimpan di temp_checkpoint pada teks $idx/${targets.size}")
                break
            }
            writeJsonToHasil(hasilFolder, name, data)
            if (gagalManual.isNotEmpty()) catatManualGagal(name, gagalManual)
            ckptFolder.findFile(name)?.delete()
            ckptFolder.findFile("$name.state")?.delete()
            log("[SELESAI] $name")
        }

        if (stopFlag) {
            log("=== Proses dihentikan. Jalankan lagi untuk melanjutkan dari checkpoint. ===")
        } else {
            log("=== SEMUA PROSES SELESAI ===")
            Toast.makeText(this@MainActivity, "Translate selesai", Toast.LENGTH_LONG).show()
        }
    }

    private fun writeJsonToHasil(folder: DocumentFile, name: String, data: JsonElement) {
        val pretty = gson.toJson(data)
        val file = folder.findFile(name) ?: folder.createFile("application/json", name)
        file?.let {
            contentResolver.openOutputStream(it.uri, "wt")?.use { out ->
                out.write(pretty.toByteArray(Charsets.UTF_8))
            }
        }
    }

    // ===================== RAPIKAN =====================
    private fun mulaiRapikan() {
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                val hasilFolder = findOrCreateFolder("hasil") ?: return@launch
                val files = hasilFolder.listFiles()
                    ?.filter { it.isFile && it.name?.endsWith(".json") == true }
                    ?: emptyList()

                log("=== Rapikan Baris (${files.size} file) ===")
                var total = 0
                files.forEachIndexed { i, file ->
                    setProgress(i + 1, files.size, file.name ?: "")
                    val jsonText = contentResolver.openInputStream(file.uri)?.use {
                        BufferedReader(InputStreamReader(it)).readText()
                    } ?: return@forEachIndexed

                    val data = JsonParser.parseString(jsonText)
                    val targets = kumpulkanSemuaTarget(file.name ?: "", data)
                    var diubah = 0
                    targets.forEach { t ->
                        if (t.lebar != null) {
                            t.apply(t.teks) // re-apply dengan wrapping baru
                            diubah++
                        }
                    }
                    if (diubah > 0) {
                        writeJsonToHasil(hasilFolder, file.name!!, data)
                        total += diubah
                        log("[RAPI] ${file.name}: $diubah blok")
                    }
                }
                log("=== Selesai rapikan. Total $total blok ===")
            } finally {
                isRunning = false
            }
        }
    }

    // ===================== PASANG MANUAL =====================
    private fun mulaiPasangManual() {
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                val manualContent = readTextFile("manual.txt")
                if (manualContent.isNullOrBlank()) {
                    log("[!] manual.txt kosong / tidak ada")
                    return@launch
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

                val hasilFolder = findOrCreateFolder("hasil") ?: return@launch
                var totalPasang = 0

                entries.forEach { (filename, map) ->
                    val file = hasilFolder.findFile(filename) ?: return@forEach
                    val jsonText = contentResolver.openInputStream(file.uri)?.use {
                        BufferedReader(InputStreamReader(it)).readText()
                    } ?: return@forEach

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
                }
                log("=== Pasang Manual selesai. Total $totalPasang baris ===")
            } finally {
                isRunning = false
            }
        }
    }


    // ===================== SCAN, EKSTRAK JS, DAN CARI TEKS =====================
    private fun semuaFile(folder: DocumentFile, output: MutableList<DocumentFile>) {
        folder.listFiles()?.forEach { file ->
            if (file.isDirectory) semuaFile(file, output)
            else if (file.isFile) output.add(file)
        }
    }

    private fun bacaFile(file: DocumentFile): String? {
        return try {
            contentResolver.openInputStream(file.uri)?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            }
        } catch (e: Exception) {
            log("[!] Gagal membaca ${file.name}: ${e.message}")
            null
        }
    }

    private fun simpanLaporan(nama: String, isi: String) {
        val root = getProjectRoot() ?: return
        val file = root.findFile(nama) ?: root.createFile("text/plain", nama)
        if (file != null) {
            contentResolver.openOutputStream(file.uri, "wt")?.use {
                it.write(isi.toByteArray(Charsets.UTF_8))
            }
            log("[SIMPAN] ${nama}")
        }
    }

    private fun mulaiScanSisa() {
        stopFlag = false
        if (isRunning || projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val files = mutableListOf<DocumentFile>()
                semuaFile(root, files)
                val hasil = mutableListOf<String>()
                val scenarioKey = getScenarioKey(files)
                val polaInggris = Regex("\\b(the|and|you|your|this|that|what|where|when|have|with|will|don't|can't|please|sorry)\\b", RegexOption.IGNORE_CASE)
                files.forEachIndexed { index, file ->
                    if (stopFlag) return@forEachIndexed
                    val name = file.name ?: return@forEachIndexed
                    if (!(name.endsWith(".json", true) || name.endsWith(".js", true) || name.endsWith(".csv", true) || name.endsWith(".txt", true) || name.endsWith(".sl", true))) return@forEachIndexed
                    var content = bacaFile(file) ?: return@forEachIndexed
                    if (name.endsWith(".sl", true)) {
                        if (scenarioKey == null) return@forEachIndexed
                        content = xorNaskah(content, scenarioKey)
                    }
                    val rel = name
                    content.lines().forEachIndexed { lineIndex, line ->
                        if (polaInggris.containsMatchIn(line) && line.trim().length >= 8) {
                            hasil.add("$rel | baris ${lineIndex + 1} | ${line.trim().take(180)}")
                        }
                    }
                    setProgress(index + 1, files.size, "Scan: $name")
                }
                val report = "=== LAPORAN SCAN TEKS BERPOTENSI INGGRIS ===\n" + hasil.joinToString("\n")
                simpanLaporan("laporan_scan_android.txt", report)
                log("=== Scan selesai: ${hasil.size} baris kandidat ===")
                Toast.makeText(this@MainActivity, "Scan selesai: ${hasil.size} temuan", Toast.LENGTH_LONG).show()
            } finally {
                isRunning = false
            }
        }
    }

    private fun mulaiEkstrakPluginJs() {
        stopFlag = false
        if (isRunning || projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val files = mutableListOf<DocumentFile>()
                semuaFile(root, files)
                val output = mutableListOf<String>()
                val literal = Regex("""(["'])(.*?)(?<!\\)\1""")
                var stringIndex = 0
                files.filter { it.name == "CNTL_TranslationOverride.js" }.forEach { file ->
                    val source = bacaFile(file) ?: return@forEach
                    source.lines().forEachIndexed { lineIndex, line ->
                        val trimmed = line.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) return@forEachIndexed
                        literal.findAll(line).forEach { match ->
                            val index = stringIndex++
                            val value = match.groupValues[2].trim()
                            if (value.contains(' ') && value.length >= 4 &&
                                value !in setOf("use strict", "true", "false", "undefined", "function")) {
                                output.add("TX_${index.toString().padStart(4, '0')} ||| $value")
                            }
                        }
                    }
                }
                simpanLaporan("teks_plugin.txt", output.joinToString("\n"))
                log("Ekstraksi Plugin JS selesai: ${output.size} teks ditemukan")
            } finally {
                isRunning = false
            }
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
        stopFlag = false
        if (isRunning) return
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val files = mutableListOf<DocumentFile>()
                semuaFile(root, files)
                val hasil = mutableListOf<String>()
                val scenarioKey = getScenarioKey(files)
                files.forEachIndexed { index, file ->
                    if (stopFlag) return@forEachIndexed
                    val name = file.name ?: return@forEachIndexed
                    if (!(name.endsWith(".json", true) || name.endsWith(".js", true) || name.endsWith(".csv", true) || name.endsWith(".txt", true) || name.endsWith(".html", true) || name.endsWith(".sl", true))) return@forEachIndexed
                    var content = bacaFile(file) ?: return@forEachIndexed
                    if (name.endsWith(".sl", true)) {
                        if (scenarioKey == null) return@forEachIndexed
                        content = xorNaskah(content, scenarioKey)
                    }
                    content.lines().forEachIndexed { lineIndex, line ->
                        if (line.contains(query, ignoreCase = true)) {
                            hasil.add("$name | baris ${lineIndex + 1} | ${line.trim().take(200)}")
                        }
                    }
                    setProgress(index + 1, files.size, "Cari: $name")
                }
                simpanLaporan("hasil_pencarian.txt", "Kata kunci: $query\n\n" + hasil.joinToString("\n"))
                log("Pencarian selesai: ${hasil.size} temuan")
            } finally {
                isRunning = false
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

    private fun copyTreeSaf(source: DocumentFile, destination: DocumentFile) {
        source.listFiles()?.forEach { child ->
            val name = child.name ?: return@forEach
            if (child.isDirectory) {
                val folder = destination.findFile(name) ?: destination.createDirectory(name)
                if (folder != null) copyTreeSaf(child, folder)
            } else if (destination.findFile(name) == null) {
                val out = destination.createFile("application/octet-stream", name)
                val bytes = contentResolver.openInputStream(child.uri)?.use { it.readBytes() }
                if (out != null && bytes != null) contentResolver.openOutputStream(out.uri)?.use { it.write(bytes) }
            }
        }
    }

    private fun saveSisaCache(cache: Map<String, String>) {
        tulisTeksRoot("cache_sisa_android.json", gson.toJson(cache))
    }

    private suspend fun translateSisaTexts(texts: List<String>, cache: MutableMap<String, String>) {
        val missing = texts.distinct().filter { it !in cache }
        missing.chunked(UKURAN_BATCH).forEachIndexed { index, batch ->
            if (stopFlag) return@forEachIndexed
            val result = translateBatch(batch.map { it to 9999 })
            batch.zip(result).forEach { (source, translated) ->
                if (translated.isNotBlank() && translated != source) cache[source] = translated
            }
            saveSisaCache(cache)
            setProgress(min((index + 1) * UKURAN_BATCH, missing.size), missing.size, "Teks tersisa")
        }
    }

    private suspend fun translateScenarioTree(source: DocumentFile, target: DocumentFile, key: Int, cache: MutableMap<String, String>) {
        source.listFiles()?.forEach { file ->
            if (stopFlag) return@forEach
            val name = file.name ?: return@forEach
            if (file.isDirectory) {
                val sub = target.findFile(name) ?: target.createDirectory(name)
                if (sub != null) translateScenarioTree(file, sub, key, cache)
            } else if (name.endsWith(".sl", true)) {
                val bytes = contentResolver.openInputStream(file.uri)?.use { it.readBytes() } ?: return@forEach
                val decoded = xorNaskah(bytes.toString(Charsets.UTF_8), key)
                val lines = decoded.split("\n")
                val parts = lines.map { extractNaskahParts(it) }
                translateSisaTexts(parts.flatten().map { it.text }, cache)
                val translated = lines.mapIndexed { i, line -> applyNaskahParts(line, parts[i], cache) }.joinToString("\n")
                val output = xorNaskah(translated, key).toByteArray(Charsets.UTF_8)
                val dest = target.findFile(name) ?: target.createFile("application/octet-stream", name)
                if (dest != null) contentResolver.openOutputStream(dest.uri, "wt")?.use { it.write(output) }
                log("[NASKAH] $name selesai diproses.")
            }
        }
    }

    private fun collectMissionTargets(element: JsonElement, setter: (JsonElement) -> Unit, out: MutableList<MissionTarget>) {
        when {
            element.isJsonObject -> element.asJsonObject.entrySet().toList().forEach { entry ->
                collectMissionTargets(entry.value, { value -> element.asJsonObject.add(entry.key, value) }, out)
            }
            element.isJsonArray -> {
                val array = element.asJsonArray
                for (i in 0 until array.size()) collectMissionTargets(array[i], { value -> array.set(i, value) }, out)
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
        stopFlag = false
        scope.launch {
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
                jsonFiles.forEachIndexed { index, file ->
                    if (stopFlag) return@forEachIndexed
                    val raw = bacaFile(file) ?: return@forEachIndexed
                    val json = try { JsonParser.parseString(raw) } catch (_: Exception) { return@forEachIndexed }
                    val targets = mutableListOf<MissionTarget>()
                    collectMissionTargets(json, { _ -> }, targets)
                    val texts = targets.flatMap { target ->
                        polaMisiAndroid.findAll(target.text).map { m ->
                            Regex("""\\(.)""").replace(m.groupValues[3]) { it.groupValues[1] }
                        }.filter { Regex("[A-Za-z]").containsMatchIn(it) }.toList()
                    }
                    translateSisaTexts(texts, cache)
                    if (targets.isNotEmpty()) {
                        val name = file.name ?: return@forEachIndexed
                        val backup = file.parentFile?.findFile(name + ".bak_mission")
                            ?: file.parentFile?.createFile("application/json", name + ".bak_mission")
                        if (backup != null && bacaFile(backup) == null) {
                            val bytes = contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
                            if (bytes != null) contentResolver.openOutputStream(backup.uri)?.use { it.write(bytes) }
                        }
                        targets.forEach { it.apply(translateMissionValue(it.text, cache)) }
                        contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(gson.toJson(json).toByteArray(Charsets.UTF_8)) }
                        missionCount += texts.size
                    }
                    setProgress(index + 1, jsonFiles.size, "Misi")
                }
                log("[MISI] $missionCount teks misi diproses.")

                // Naskah tersandi .sl: hanya ubah jika konfigurasi TS_Decode dikenali.
                val scenario = root.findFile("scenario")
                val slFiles = all.filter { it.name?.endsWith(".sl", true) == true }
                if (scenario != null && slFiles.isNotEmpty()) {
                    val key = getScenarioKey(all)
                    if (key == null) log("[NASKAH] TS_Decode tidak ditemukan; .sl tidak diubah.")
                    else {
                        val original = root.findFile("scenario_ori") ?: root.createDirectory("scenario_ori")
                        if (original != null) {
                            if (original.listFiles().isNullOrEmpty()) {
                                copyTreeSaf(scenario, original)
                                log("[NASKAH] Backup dibuat: scenario_ori/")
                            }
                            translateScenarioTree(original, scenario, key, cache)
                        }
                    }
                } else log("[NASKAH] Folder scenario/*.sl tidak ditemukan.")
                log("=== TERJEMAHAN TEKS TERSISA SELESAI ===")
            } catch (e: Exception) { log("[TEKS SISA ERROR] ${e.message}") }
            finally { isRunning = false }
        }
    }


    private fun catatManualGagal(filename: String, texts: List<String>) {
        val current = readTextFile("manual.txt").orEmpty()
        val known = current.lines().filter { it.startsWith("ASLI:") }.map { it.removePrefix("ASLI:").trim() }.toSet()
        val pending = texts.distinct().filter { it.isNotBlank() && it !in known }
        if (pending.isEmpty()) return
        val start = current.lines().count { it.startsWith("### ") } + 1
        val extra = pending.mapIndexed { index, text ->
            "### ${start + index} | $filename\nASLI: $text\nARTI: \n"
        }.joinToString("\n")
        tulisTeksRoot("manual.txt", current.trimEnd() + if (current.isBlank()) extra else "\n\n" + extra)
        log("[MANUAL] ${pending.size} teks gagal ditambahkan ke manual.txt")
    }

    private fun tulisTeksRoot(name: String, content: String) {
        val root = getProjectRoot() ?: return
        val file = root.findFile(name) ?: root.createFile("text/plain", name)
        file?.let { contentResolver.openOutputStream(it.uri, "wt")?.use { out -> out.write(content.toByteArray(Charsets.UTF_8)) } }
    }

    private fun mulaiResetManual() {
        val content = readTextFile("manual.txt")
        if (content == null) { log("[!] manual.txt tidak ditemukan"); return }
        tulisTeksRoot("manual_backup.txt", content)
        tulisTeksRoot("manual.txt", content.lines().joinToString("\n") { if (it.startsWith("ARTI:")) "ARTI: " else it })
        log("[MANUAL] Semua ARTI dikosongkan. Backup: manual_backup.txt")
    }

    private fun mulaiSamakanManual() {
        val content = readTextFile("manual.txt")
        if (content == null) { log("[!] manual.txt tidak ditemukan"); return }
        var asli = ""
        var count = 0
        val updated = content.lines().map { line ->
            when {
                line.startsWith("ASLI:") -> { asli = line.removePrefix("ASLI:").trim(); line }
                line.startsWith("ARTI:") && line.removePrefix("ARTI:").isBlank() && asli.isNotBlank() -> { count++; "ARTI: $asli" }
                else -> line
            }
        }.joinToString("\n")
        tulisTeksRoot("manual.txt", updated)
        log("[MANUAL] $count baris kosong disamakan dengan ASLI.")
    }

    private fun mulaiIsiManual() {
        stopFlag = false
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                val content = readTextFile("manual.txt")
                if (content.isNullOrBlank()) { log("[!] manual.txt kosong/tidak ditemukan"); return@launch }
                if (apiKeys.isEmpty()) loadKeysAndKamus()
                if (apiKeys.isEmpty()) { log("[!] api_keys.txt belum ada atau kosong"); return@launch }
                val lines = content.lines().toMutableList()
                val pending = mutableListOf<Pair<Int, String>>()
                var asli = ""
                lines.forEachIndexed { index, line ->
                    when {
                        line.startsWith("ASLI:") -> asli = line.removePrefix("ASLI:").trim()
                        line.startsWith("ARTI:") && line.removePrefix("ARTI:").isBlank() && asli.isNotBlank() -> pending.add(index to asli)
                    }
                }
                if (pending.isEmpty()) { log("[MANUAL] Tidak ada kolom ARTI kosong."); return@launch }
                val backup = "manual_backup_${System.currentTimeMillis()}.txt"
                tulisTeksRoot(backup, content)
                log("[MANUAL] Backup dibuat: $backup | antrean ${pending.size} teks")
                pending.chunked(8).forEachIndexed { batchIndex, batch ->
                    if (stopFlag) return@forEachIndexed
                    val translated = translateBatch(batch.map { it.second to null })
                    batch.zip(translated).forEach { (entry, result) -> if (result.isNotBlank()) lines[entry.first] = "ARTI: $result" }
                    tulisTeksRoot("manual.txt", lines.joinToString("\n"))
                    setProgress(min((batchIndex + 1) * 8, pending.size), pending.size, "manual.txt")
                }
                log("[MANUAL] Pengisian selesai.")
            } catch (e: Exception) { log("[MANUAL ERROR] ${e.message}") }
            finally { isRunning = false }
        }
    }

    private fun mulaiTerjemahPluginJs() {
        stopFlag = false
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                if (apiKeys.isEmpty()) loadKeysAndKamus()
                if (apiKeys.isEmpty()) { log("[!] api_keys.txt belum ada atau kosong"); return@launch }
                val source = readTextFile("teks_plugin.txt")
                if (source.isNullOrBlank()) { log("[!] teks_plugin.txt tidak ditemukan"); return@launch }
                val entries = source.lines().mapNotNull { line ->
                    val p = line.split(" ||| ", limit = 2)
                    if (p.size == 2 && p[0].startsWith("TX_")) p[0] to p[1] else null
                }
                val output = entries.toMutableList()
                entries.chunked(10).forEachIndexed { index, batch ->
                    if (stopFlag) return@forEachIndexed
                    val results = translateBatch(batch.map { it.second to null })
                    batch.forEachIndexed { i, pair ->
                        val at = output.indexOfFirst { it.first == pair.first }
                        if (at >= 0 && results[i].isNotBlank()) output[at] = pair.first to results[i]
                    }
                    tulisTeksRoot("teks_plugin.txt", output.joinToString("\n") { "${it.first} ||| ${it.second}" })
                    setProgress(min((index + 1) * 10, entries.size), entries.size, "Plugin JS")
                }
                log("[JS] Terjemahan teks_plugin.txt selesai.")
            } catch (e: Exception) { log("[JS ERROR] ${e.message}") }
            finally { isRunning = false }
        }
    }

    private fun mulaiImporPluginJs() {
        stopFlag = false
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val all = mutableListOf<DocumentFile>()
                semuaFile(root, all)
                val plugin = all.firstOrNull { it.name == "CNTL_TranslationOverride.js" }
                if (plugin == null) { log("[!] CNTL_TranslationOverride.js tidak ditemukan"); return@launch }
                val txt = readTextFile("teks_plugin.txt")
                if (txt.isNullOrBlank()) { log("[!] teks_plugin.txt kosong/tidak ditemukan"); return@launch }
                val map = txt.lines().mapNotNull {
                    val p = it.split(" ||| ", limit = 2)
                    if (p.size == 2 && p[0].startsWith("TX_")) p[0] to p[1] else null
                }.toMap()
                if (map.isEmpty()) { log("[!] Format teks_plugin.txt tidak sesuai. Ekstrak ulang."); return@launch }
                val original = bacaFile(plugin) ?: return@launch
                val backup = plugin.parentFile?.findFile(plugin.name + ".bak") ?: plugin.parentFile?.createFile("text/plain", plugin.name + ".bak")
                if (backup != null && bacaFile(backup) == null) contentResolver.openOutputStream(backup.uri)?.use { it.write(original.toByteArray(Charsets.UTF_8)) }
                val regex = Regex("""(["'])(.*?)(?<!\\\\)\\1""")
                var index = 0
                val updated = regex.replace(original) { m ->
                    val key = "TX_${index.toString().padStart(4, '0')}"
                    index++
                    val value = map[key]
                    if (value == null) m.value else {
                        val q = m.groupValues[1]
                        q + value.replace("\\", "\\\\").replace(q, "\\$q") + q
                    }
                }
                contentResolver.openOutputStream(plugin.uri, "wt")?.use { it.write(updated.toByteArray(Charsets.UTF_8)) }
                log("[JS] Impor selesai. Backup: ${plugin.name}.bak")
            } catch (e: Exception) { log("[JS ERROR] ${e.message}") }
            finally { isRunning = false }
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
                ch == '"' && quoted && i + 1 < text.length && text[i + 1] == '"' -> { field.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                ch == ',' && !quoted -> { row.add(field.toString()); field.setLength(0) }
                (ch == '\n' || ch == '\r') && !quoted -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row.add(field.toString()); field.setLength(0); rows.add(row); row = mutableListOf()
                }
                else -> field.append(ch)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
        return rows
    }

    private fun encodeCsv(rows: List<List<String>>): String = rows.joinToString("\r\n") { row ->
        row.joinToString(",") { v ->
            if (v.contains(',') || v.contains('"') || v.contains('\n') || v.contains('\r')) "\"" + v.replace("\"", "\"\"") + "\"" else v
        }
    } + "\r\n"


    private fun pasangCsvKeGame() {
        val root = getProjectRoot() ?: return
        val source = root.findFile("hasil_csv")?.findFile("game_messages.csv")
        val target = root.findFile("game_messages.csv")
        if (source == null || target == null) { log("[CSV] Hasil atau file game_messages.csv asli tidak ditemukan."); return }
        AlertDialog.Builder(this).setTitle("Pasang CSV")
            .setMessage("Timpa game_messages.csv dengan hasil terjemahan? File asli akan dicadangkan sebagai game_messages.csv.asli.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Pasang") { _, _ ->
                try {
                    val backup = root.findFile("game_messages.csv.asli") ?: root.createFile("text/csv", "game_messages.csv.asli")
                    if (backup != null && bacaFile(backup) == null) {
                        val bytes = contentResolver.openInputStream(target.uri)?.use { it.readBytes() }
                        if (bytes != null) contentResolver.openOutputStream(backup.uri)?.use { it.write(bytes) }
                    }
                    val bytes = contentResolver.openInputStream(source.uri)?.use { it.readBytes() }
                    if (bytes != null) contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) }
                    log("[CSV] Hasil dipasang. Backup: game_messages.csv.asli")
                } catch (e: Exception) { log("[CSV ERROR] ${e.message}") }
            }.show()
    }

    private fun pulihkanCsvAsli() {
        try {
            val root = getProjectRoot() ?: return
            val backup = root.findFile("game_messages.csv.asli")
            val target = root.findFile("game_messages.csv")
            if (backup == null || target == null) { log("[CSV] Backup asli tidak ditemukan."); return }
            val bytes = contentResolver.openInputStream(backup.uri)?.use { it.readBytes() } ?: return
            contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) }
            log("[CSV] File asli berhasil dipulihkan.")
        } catch (e: Exception) { log("[CSV ERROR] ${e.message}") }
    }

    private fun cekCsvKepanjangan() {
        try {
            val root = getProjectRoot() ?: return
            val file = root.findFile("hasil_csv")?.findFile("game_messages.csv")
            if (file == null) { log("[CSV] Hasil CSV belum tersedia."); return }
            val rows = parseCsv(bacaFile(file) ?: return)
            if (rows.isEmpty()) return
            val col = rows[0].indexOf("en")
            if (col < 0) { log("[CSV] Kolom en tidak ditemukan."); return }
            val longRows = rows.drop(1).filter { row -> (row.getOrNull(col)?.count { it == '\n' } ?: 0) >= 4 }
            simpanLaporan("dialog_kepanjangan.txt", longRows.joinToString("\n\n") { row ->
                "${row.getOrNull(3).orEmpty()}\n${row.getOrNull(col).orEmpty()}"
            })
            log("[CSV] ${longRows.size} teks lebih dari 4 baris. Laporan: dialog_kepanjangan.txt")
        } catch (e: Exception) { log("[CSV ERROR] ${e.message}") }
    }

    private fun mulaiTranslateCsv() {
        stopFlag = false
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                if (apiKeys.isEmpty()) loadKeysAndKamus()
                if (apiKeys.isEmpty()) { log("[CSV] api_keys.txt belum ada atau kosong"); return@launch }
                val root = getProjectRoot() ?: return@launch
                val file = root.findFile("game_messages.csv")
                if (file == null) { log("[CSV] game_messages.csv tidak ditemukan di folder utama"); return@launch }
                val rows = parseCsv(bacaFile(file) ?: return@launch).map { it.toMutableList() }.toMutableList()
                if (rows.isEmpty()) { log("[CSV] File kosong"); return@launch }
                val col = rows[0].indexOf("en")
                if (col < 0) { log("[CSV] Kolom 'en' tidak ditemukan"); return@launch }
                val allTexts = rows.drop(1).mapNotNull { it.getOrNull(col) }.filter { it.isNotBlank() && POLA_KODE_RPGM.replace(it, "").isNotBlank() }.distinct()
                val cache = mutableMapOf<String, String>()
                readTextFile("cache_csv_android.json")?.let { saved ->
                    try { JsonParser.parseString(saved).asJsonObject.entrySet().forEach { cache[it.key] = it.value.asString } }
                    catch (_: Exception) {}
                }
                val texts = allTexts.filter { it !in cache }
                log("[CSV] Teks baru/perlu dicoba ulang: ${texts.size} | cache: ${cache.size}")
                texts.chunked(25).forEachIndexed { index, batch ->
                    if (stopFlag) return@forEachIndexed
                    val translated = translateBatch(batch.map { it to 62 })
                    batch.zip(translated).forEach { (a, b) -> if (b.isNotBlank() && b != a) cache[a] = b }
                    tulisTeksRoot("cache_csv_android.json", gson.toJson(cache))
                    setProgress(min((index + 1) * 25, texts.size), texts.size, "CSV")
                }
                rows.drop(1).forEach { r -> if (r.size > col) cache[r[col]]?.let { r[col] = it } }
                val folder = root.findFile("hasil_csv") ?: root.createDirectory("hasil_csv")
                val out = folder?.findFile("game_messages.csv") ?: folder?.createFile("text/csv", "game_messages.csv")
                if (out != null) contentResolver.openOutputStream(out.uri, "wt")?.use { it.write(encodeCsv(rows).toByteArray(Charsets.UTF_8)) }
                log("[CSV] Selesai. ${cache.size} teks diterjemahkan ke hasil_csv/game_messages.csv")
            } catch (e: Exception) { log("[CSV ERROR] ${e.message}") }
            finally { isRunning = false }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
}gameVariables\\.setValue\\(\\s*21\\s*,\\s*)(["'])((?:\\\\.|(?!\\2).)*)\\2(\\s*\\)\\s*;?\\s*)\$""")

    // ===================== STATE =====================
    private var projectUri: Uri? = null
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
    private var isRunning = false
    private var stopFlag = false

    // ===================== SAF =====================
    private val openTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            projectUri = uri
            log("Folder proyek dipilih: $uri")
            loadKeysAndKamus()
            statusText.text = "Folder siap"
        }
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
        root.addView(btnPilihFolder)

        val tabs = TabLayout(this).apply {
            tabMode = TabLayout.MODE_SCROLLABLE
            setBackgroundColor(0xFFE8EAF6.toInt())
        }
        listOf("Translate JSON", "Pengisi manual.txt", "Scan & Plugin JS", "Teks Tersisa", "Translate CSV", "Cari Teks").forEach {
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
        action(jsonPage, "Pasang manual.txt ke hasil") { mulaiPasangManual() }

        // Tab 2 — manual.txt
        val manualPage = makePage()
        description(manualPage, "Kelola terjemahan manual. File manual.txt dibaca dari folder utama proyek. Pengisian otomatis dan penyamaan baris gagal akan ditambahkan pada tahap porting modul manual.")
        action(manualPage, "Pasang Isi manual.txt") { mulaiPasangManual() }
        action(manualPage, "Buka petunjuk format manual.txt") {
            AlertDialog.Builder(this).setTitle("Format manual.txt")
                .setMessage("Setiap entri menggunakan format:\n### nomor | nama_file.json\nASLI: teks asli\nARTI: hasil terjemahan\n\nSimpan manual.txt di folder utama proyek, lalu tekan Pasang Isi manual.txt.")
                .setPositiveButton("Mengerti", null).show()
        }

        // Tab 3 — Plugin JS
        val jsPage = makePage()
        description(jsPage, "Pindai teks Inggris dan ekstrak string dari plugin JavaScript. Hasil ekstraksi disimpan sebagai teks_plugin.txt. Impor kembali dengan backup otomatis akan dilengkapi pada tahap berikutnya.")
        action(jsPage, "Scan Sisa Inggris") { mulaiScanSisa() }
        action(jsPage, "Ekstrak Plugin JS → teks_plugin.txt") { mulaiEkstrakPluginJs() }

        // Tab 4 — Teks tersisa
        val sisaPage = makePage()
        description(sisaPage, "Pemeriksaan teks yang belum diterjemahkan di file game. Hasil scan disimpan sebagai laporan_scan_android.txt.")
        action(sisaPage, "Scan Sisa Teks Inggris") { mulaiScanSisa() }
        action(sisaPage, "Terjemahkan Misi + Naskah .sl") { mulaiTerjemahTeksTersisa() }
        action(sisaPage, "Cari Teks di Seluruh Proyek") { dialogCariTeks() }

        // Tab 5 — CSV
        val csvPage = makePage()
        description(csvPage, "Modul CSV untuk menerjemahkan file tabel game akan memakai mesin terjemahan dan perlindungan teks yang sama. Modul ini belum diaktifkan agar data CSV asli tidak berubah sebelum parser dan backup selesai diuji.")
        action(csvPage, "Pilih folder proyek") { openTreeLauncher.launch(null) }

        // Tab 6 — Cari teks
        val cariPage = makePage()
        description(cariPage, "Cari kata atau kalimat pada file JSON, JS, CSV, TXT, dan HTML. Hasil disimpan ke hasil_pencarian.txt.")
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
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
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
            textSize = 11f
            setPadding(8)
            setBackgroundColor(0xFF1E1E1E.toInt())
            setTextColor(0xFFEEEEEE.toInt())
        }
        val logScroll = ScrollView(this).apply {
            addView(logBox)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 150
            )
        }
        root.addView(logScroll)
        setContentView(root)

        log("=== RPG Maker MV/MZ All-in-One Suite v2.7 Android ===")
        log("Pilih tab modul, pilih folder game, lalu jalankan tombol proses.")
        log("Modul Pengganti Font tidak disertakan sesuai spesifikasi.")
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
        return contentResolver.openInputStream(file.uri)?.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
        }
    }

    private fun writeTextFile(folder: DocumentFile?, name: String, content: String): Boolean {
        if (folder == null) return false
        val file = folder.findFile(name) ?: folder.createFile("text/plain", name) ?: return false
        contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
        }
        return true
    }

    private fun log(msg: String) {
        runOnUiThread {
            logBox.append("${msg}\n")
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
        val dataFolder = findOrCreateFolder("data")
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

        val model = MODELS[modelIndex]
        val key = apiKeys[keyIndex]

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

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
            .url(url)
            .addHeader("x-goog-api-key", key)
            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    when (response.code) {
                        200 -> {
                            val body = response.body?.string() ?: return@use null
                            val json = JSONObject(body)
                            val candidates = json.optJSONArray("candidates") ?: return@use null
                            if (candidates.length() == 0) return@use null
                            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return@use null
                            val parts = content.optJSONArray("parts") ?: return@use null
                            val sb = StringBuilder()
                            for (i in 0 until parts.length()) {
                                val p = parts.getJSONObject(i)
                                if (!p.optBoolean("thought", false)) {
                                    sb.append(p.optString("text", ""))
                                }
                            }
                            delay(DELAY_MS)
                            sb.toString().ifBlank { null }
                        }
                        401, 403 -> {
                            log("[Key ${keyIndex + 1}] Error ${response.code}, ganti key...")
                            if (keyIndex + 1 < apiKeys.size) {
                                keyIndex++
                                return@use panggilGemini(prompt, modeJson) // retry
                            } else if (modelIndex + 1 < MODELS.size) {
                                modelIndex++
                                keyIndex = 0
                                log("[MODEL] Ganti ke ${MODELS[modelIndex]}")
                                return@use panggilGemini(prompt, modeJson)
                            }
                            null
                        }
                        429 -> {
                            log("[429] Limit, tunggu & ganti key...")
                            delay(20000)
                            if (keyIndex + 1 < apiKeys.size) {
                                keyIndex++
                                return@use panggilGemini(prompt, modeJson)
                            } else if (modelIndex + 1 < MODELS.size) {
                                modelIndex++
                                keyIndex = 0
                                return@use panggilGemini(prompt, modeJson)
                            }
                            null
                        }
                        else -> {
                            log("[!] HTTP ${response.code}")
                            null
                        }
                    }
                }
            } catch (e: Exception) {
                log("[!] Koneksi error: ${e.message}")
                null
            }
        }
    }

    private suspend fun translateSingle(text: String, lebarMaks: Int?): String {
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

        val mentah = panggilGemini(prompt) ?: return text

        if (!kodeLengkap(mentah, daftarKode)) {
            log("[!] Token kode hilang, pertahankan asli")
            return text
        }

        val pulih = pulihkanKode(mentah, daftarKode)
        return rapikanHasil(text, pulih, lebarMaks)
    }

    private suspend fun translateBatch(items: List<Pair<String, Int?>>): List<String> {
        if (items.isEmpty()) return emptyList()
        if (items.size == 1) return listOf(translateSingle(items[0].first, items[0].second))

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
            return items.map { translateSingle(it.first, it.second) }
        }

        return try {
            val hasilList: List<String> = gson.fromJson(mentah, object : TypeToken<List<String>>() {}.type)
            if (hasilList.size != items.size) {
                log("[INFO] Jumlah tidak cocok, bagi dua...")
                val mid = items.size / 2
                return translateBatch(items.subList(0, mid)) + translateBatch(items.subList(mid, items.size))
            }

            hasilList.mapIndexed { idx, h ->
                val (asli, lebar) = items[idx]
                val kode = petaKode[idx]
                if (kamus.containsKey(asli.trim()) || namaKarakter.contains(asli.trim())) {
                    kamus[asli.trim()] ?: asli
                } else if (!kodeLengkap(h, kode)) {
                    translateSingle(asli, lebar)
                } else {
                    rapikanHasil(asli, pulihkanKode(h, kode), lebar)
                }
            }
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
        if (apiKeys.isEmpty()) {
            Toast.makeText(this, "api_keys.txt kosong / tidak ditemukan", Toast.LENGTH_SHORT).show()
            return
        }

        isRunning = true
        stopFlag = false
        scope.launch {
            try {
                prosesTranslate()
            } catch (e: Exception) {
                log("[ERROR] ${e.message}")
            } finally {
                isRunning = false
                statusText.text = "Selesai / Dihentikan"
            }
        }
    }

    private suspend fun prosesTranslate() {
        val dataFolder = findOrCreateFolder("data") ?: run {
            log("[!] Folder data tidak ditemukan")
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
            val stateFile = ckptFolder.findFile("$name.state")
            val jsonText = (checkpoint?.let { bacaFile(it) } ?: bacaFile(file))
            if (jsonText.isNullOrBlank()) {
                log("[!] Gagal membaca $name")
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

            val mulaiDari = stateFile?.let { bacaFile(it)?.trim()?.toIntOrNull() } ?: 0
            var idx = mulaiDari.coerceIn(0, targets.size)
            log("[PROSES] $name | ${targets.size} teks | lanjut dari $idx")
            while (idx < targets.size) {
                if (stopFlag) break
                val end = min(idx + UKURAN_BATCH, targets.size)
                val batch = targets.subList(idx, end)
                val translated = translateBatch(batch.map { it.teks to it.lebar })
                batch.zip(translated).forEach { (target, result) ->
                    if (result.trim() == target.teks.trim() &&
                        target.teks.trim() !in kamus && target.teks.trim() !in namaKarakter &&
                        Regex("[A-Za-z]").containsMatchIn(POLA_KODE_RPGM.replace(target.teks, ""))) {
                        gagalManual.add(target.teks)
                    }
                    target.apply(result)
                }
                konteks.addAll(translated.filter { it.isNotBlank() })
                while (konteks.size > JUMLAH_KONTEKS) konteks.removeAt(0)
                idx = end

                // Simpan data dan indeks setiap batch agar aman jika aplikasi ditutup.
                writeJsonToHasil(ckptFolder, name, data)
                val state = ckptFolder.findFile("$name.state")
                    ?: ckptFolder.createFile("text/plain", "$name.state")
                state?.let { contentResolver.openOutputStream(it.uri, "wt")?.use { out ->
                    out.write(idx.toString().toByteArray(Charsets.UTF_8))
                } }
                setProgress(idx, targets.size, "$name • $idx/${targets.size}")
            }

            if (stopFlag) {
                log("[CHECKPOINT] $name tersimpan di temp_checkpoint pada teks $idx/${targets.size}")
                break
            }
            writeJsonToHasil(hasilFolder, name, data)
            if (gagalManual.isNotEmpty()) catatManualGagal(name, gagalManual)
            ckptFolder.findFile(name)?.delete()
            ckptFolder.findFile("$name.state")?.delete()
            log("[SELESAI] $name")
        }

        if (stopFlag) {
            log("=== Proses dihentikan. Jalankan lagi untuk melanjutkan dari checkpoint. ===")
        } else {
            log("=== SEMUA PROSES SELESAI ===")
            Toast.makeText(this@MainActivity, "Translate selesai", Toast.LENGTH_LONG).show()
        }
    }

    private fun writeJsonToHasil(folder: DocumentFile, name: String, data: JsonElement) {
        val pretty = gson.toJson(data)
        val file = folder.findFile(name) ?: folder.createFile("application/json", name)
        file?.let {
            contentResolver.openOutputStream(it.uri, "wt")?.use { out ->
                out.write(pretty.toByteArray(Charsets.UTF_8))
            }
        }
    }

    // ===================== RAPIKAN =====================
    private fun mulaiRapikan() {
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                val hasilFolder = findOrCreateFolder("hasil") ?: return@launch
                val files = hasilFolder.listFiles()
                    ?.filter { it.isFile && it.name?.endsWith(".json") == true }
                    ?: emptyList()

                log("=== Rapikan Baris (${files.size} file) ===")
                var total = 0
                files.forEachIndexed { i, file ->
                    setProgress(i + 1, files.size, file.name ?: "")
                    val jsonText = contentResolver.openInputStream(file.uri)?.use {
                        BufferedReader(InputStreamReader(it)).readText()
                    } ?: return@forEachIndexed

                    val data = JsonParser.parseString(jsonText)
                    val targets = kumpulkanSemuaTarget(file.name ?: "", data)
                    var diubah = 0
                    targets.forEach { t ->
                        if (t.lebar != null) {
                            t.apply(t.teks) // re-apply dengan wrapping baru
                            diubah++
                        }
                    }
                    if (diubah > 0) {
                        writeJsonToHasil(hasilFolder, file.name!!, data)
                        total += diubah
                        log("[RAPI] ${file.name}: $diubah blok")
                    }
                }
                log("=== Selesai rapikan. Total $total blok ===")
            } finally {
                isRunning = false
            }
        }
    }

    // ===================== PASANG MANUAL =====================
    private fun mulaiPasangManual() {
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                val manualContent = readTextFile("manual.txt")
                if (manualContent.isNullOrBlank()) {
                    log("[!] manual.txt kosong / tidak ada")
                    return@launch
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

                val hasilFolder = findOrCreateFolder("hasil") ?: return@launch
                var totalPasang = 0

                entries.forEach { (filename, map) ->
                    val file = hasilFolder.findFile(filename) ?: return@forEach
                    val jsonText = contentResolver.openInputStream(file.uri)?.use {
                        BufferedReader(InputStreamReader(it)).readText()
                    } ?: return@forEach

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
                }
                log("=== Pasang Manual selesai. Total $totalPasang baris ===")
            } finally {
                isRunning = false
            }
        }
    }


    // ===================== SCAN, EKSTRAK JS, DAN CARI TEKS =====================
    private fun semuaFile(folder: DocumentFile, output: MutableList<DocumentFile>) {
        folder.listFiles()?.forEach { file ->
            if (file.isDirectory) semuaFile(file, output)
            else if (file.isFile) output.add(file)
        }
    }

    private fun bacaFile(file: DocumentFile): String? {
        return try {
            contentResolver.openInputStream(file.uri)?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            }
        } catch (e: Exception) {
            log("[!] Gagal membaca ${file.name}: ${e.message}")
            null
        }
    }

    private fun simpanLaporan(nama: String, isi: String) {
        val root = getProjectRoot() ?: return
        val file = root.findFile(nama) ?: root.createFile("text/plain", nama)
        if (file != null) {
            contentResolver.openOutputStream(file.uri, "wt")?.use {
                it.write(isi.toByteArray(Charsets.UTF_8))
            }
            log("[SIMPAN] ${nama}")
        }
    }

    private fun mulaiScanSisa() {
        stopFlag = false
        if (isRunning || projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val files = mutableListOf<DocumentFile>()
                semuaFile(root, files)
                val hasil = mutableListOf<String>()
                val scenarioKey = getScenarioKey(files)
                val polaInggris = Regex("\\b(the|and|you|your|this|that|what|where|when|have|with|will|don't|can't|please|sorry)\\b", RegexOption.IGNORE_CASE)
                files.forEachIndexed { index, file ->
                    if (stopFlag) return@forEachIndexed
                    val name = file.name ?: return@forEachIndexed
                    if (!(name.endsWith(".json", true) || name.endsWith(".js", true) || name.endsWith(".csv", true) || name.endsWith(".txt", true) || name.endsWith(".sl", true))) return@forEachIndexed
                    var content = bacaFile(file) ?: return@forEachIndexed
                    if (name.endsWith(".sl", true)) {
                        if (scenarioKey == null) return@forEachIndexed
                        content = xorNaskah(content, scenarioKey)
                    }
                    val rel = name
                    content.lines().forEachIndexed { lineIndex, line ->
                        if (polaInggris.containsMatchIn(line) && line.trim().length >= 8) {
                            hasil.add("$rel | baris ${lineIndex + 1} | ${line.trim().take(180)}")
                        }
                    }
                    setProgress(index + 1, files.size, "Scan: $name")
                }
                val report = "=== LAPORAN SCAN TEKS BERPOTENSI INGGRIS ===\n" + hasil.joinToString("\n")
                simpanLaporan("laporan_scan_android.txt", report)
                log("=== Scan selesai: ${hasil.size} baris kandidat ===")
                Toast.makeText(this@MainActivity, "Scan selesai: ${hasil.size} temuan", Toast.LENGTH_LONG).show()
            } finally {
                isRunning = false
            }
        }
    }

    private fun mulaiEkstrakPluginJs() {
        stopFlag = false
        if (isRunning || projectUri == null) {
            Toast.makeText(this, "Pilih folder proyek terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val files = mutableListOf<DocumentFile>()
                semuaFile(root, files)
                val output = mutableListOf<String>()
                val literal = Regex("""(["'])(.*?)(?<!\\)\1""")
                var stringIndex = 0
                files.filter { it.name == "CNTL_TranslationOverride.js" }.forEach { file ->
                    val source = bacaFile(file) ?: return@forEach
                    source.lines().forEachIndexed { lineIndex, line ->
                        val trimmed = line.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) return@forEachIndexed
                        literal.findAll(line).forEach { match ->
                            val index = stringIndex++
                            val value = match.groupValues[2].trim()
                            if (value.contains(' ') && value.length >= 4 &&
                                value !in setOf("use strict", "true", "false", "undefined", "function")) {
                                output.add("TX_${index.toString().padStart(4, '0')} ||| $value")
                            }
                        }
                    }
                }
                simpanLaporan("teks_plugin.txt", output.joinToString("\n"))
                log("Ekstraksi Plugin JS selesai: ${output.size} teks ditemukan")
            } finally {
                isRunning = false
            }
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
        stopFlag = false
        if (isRunning) return
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val files = mutableListOf<DocumentFile>()
                semuaFile(root, files)
                val hasil = mutableListOf<String>()
                val scenarioKey = getScenarioKey(files)
                files.forEachIndexed { index, file ->
                    if (stopFlag) return@forEachIndexed
                    val name = file.name ?: return@forEachIndexed
                    if (!(name.endsWith(".json", true) || name.endsWith(".js", true) || name.endsWith(".csv", true) || name.endsWith(".txt", true) || name.endsWith(".html", true) || name.endsWith(".sl", true))) return@forEachIndexed
                    var content = bacaFile(file) ?: return@forEachIndexed
                    if (name.endsWith(".sl", true)) {
                        if (scenarioKey == null) return@forEachIndexed
                        content = xorNaskah(content, scenarioKey)
                    }
                    content.lines().forEachIndexed { lineIndex, line ->
                        if (line.contains(query, ignoreCase = true)) {
                            hasil.add("$name | baris ${lineIndex + 1} | ${line.trim().take(200)}")
                        }
                    }
                    setProgress(index + 1, files.size, "Cari: $name")
                }
                simpanLaporan("hasil_pencarian.txt", "Kata kunci: $query\n\n" + hasil.joinToString("\n"))
                log("Pencarian selesai: ${hasil.size} temuan")
            } finally {
                isRunning = false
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

    private fun copyTreeSaf(source: DocumentFile, destination: DocumentFile) {
        source.listFiles()?.forEach { child ->
            val name = child.name ?: return@forEach
            if (child.isDirectory) {
                val folder = destination.findFile(name) ?: destination.createDirectory(name)
                if (folder != null) copyTreeSaf(child, folder)
            } else if (destination.findFile(name) == null) {
                val out = destination.createFile("application/octet-stream", name)
                val bytes = contentResolver.openInputStream(child.uri)?.use { it.readBytes() }
                if (out != null && bytes != null) contentResolver.openOutputStream(out.uri)?.use { it.write(bytes) }
            }
        }
    }

    private fun saveSisaCache(cache: Map<String, String>) {
        tulisTeksRoot("cache_sisa_android.json", gson.toJson(cache))
    }

    private suspend fun translateSisaTexts(texts: List<String>, cache: MutableMap<String, String>) {
        val missing = texts.distinct().filter { it !in cache }
        missing.chunked(UKURAN_BATCH).forEachIndexed { index, batch ->
            if (stopFlag) return@forEachIndexed
            val result = translateBatch(batch.map { it to 9999 })
            batch.zip(result).forEach { (source, translated) ->
                if (translated.isNotBlank() && translated != source) cache[source] = translated
            }
            saveSisaCache(cache)
            setProgress(min((index + 1) * UKURAN_BATCH, missing.size), missing.size, "Teks tersisa")
        }
    }

    private suspend fun translateScenarioTree(source: DocumentFile, target: DocumentFile, key: Int, cache: MutableMap<String, String>) {
        source.listFiles()?.forEach { file ->
            if (stopFlag) return@forEach
            val name = file.name ?: return@forEach
            if (file.isDirectory) {
                val sub = target.findFile(name) ?: target.createDirectory(name)
                if (sub != null) translateScenarioTree(file, sub, key, cache)
            } else if (name.endsWith(".sl", true)) {
                val bytes = contentResolver.openInputStream(file.uri)?.use { it.readBytes() } ?: return@forEach
                val decoded = xorNaskah(bytes.toString(Charsets.UTF_8), key)
                val lines = decoded.split("\n")
                val parts = lines.map { extractNaskahParts(it) }
                translateSisaTexts(parts.flatten().map { it.text }, cache)
                val translated = lines.mapIndexed { i, line -> applyNaskahParts(line, parts[i], cache) }.joinToString("\n")
                val output = xorNaskah(translated, key).toByteArray(Charsets.UTF_8)
                val dest = target.findFile(name) ?: target.createFile("application/octet-stream", name)
                if (dest != null) contentResolver.openOutputStream(dest.uri, "wt")?.use { it.write(output) }
                log("[NASKAH] $name selesai diproses.")
            }
        }
    }

    private fun collectMissionTargets(element: JsonElement, setter: (JsonElement) -> Unit, out: MutableList<MissionTarget>) {
        when {
            element.isJsonObject -> element.asJsonObject.entrySet().toList().forEach { entry ->
                collectMissionTargets(entry.value, { value -> element.asJsonObject.add(entry.key, value) }, out)
            }
            element.isJsonArray -> {
                val array = element.asJsonArray
                for (i in 0 until array.size()) collectMissionTargets(array[i], { value -> array.set(i, value) }, out)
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
        stopFlag = false
        scope.launch {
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
                jsonFiles.forEachIndexed { index, file ->
                    if (stopFlag) return@forEachIndexed
                    val raw = bacaFile(file) ?: return@forEachIndexed
                    val json = try { JsonParser.parseString(raw) } catch (_: Exception) { return@forEachIndexed }
                    val targets = mutableListOf<MissionTarget>()
                    collectMissionTargets(json, { _ -> }, targets)
                    val texts = targets.flatMap { target ->
                        polaMisiAndroid.findAll(target.text).map { m ->
                            Regex("""\\(.)""").replace(m.groupValues[3]) { it.groupValues[1] }
                        }.filter { Regex("[A-Za-z]").containsMatchIn(it) }.toList()
                    }
                    translateSisaTexts(texts, cache)
                    if (targets.isNotEmpty()) {
                        val name = file.name ?: return@forEachIndexed
                        val backup = file.parentFile?.findFile(name + ".bak_mission")
                            ?: file.parentFile?.createFile("application/json", name + ".bak_mission")
                        if (backup != null && bacaFile(backup) == null) {
                            val bytes = contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
                            if (bytes != null) contentResolver.openOutputStream(backup.uri)?.use { it.write(bytes) }
                        }
                        targets.forEach { it.apply(translateMissionValue(it.text, cache)) }
                        contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(gson.toJson(json).toByteArray(Charsets.UTF_8)) }
                        missionCount += texts.size
                    }
                    setProgress(index + 1, jsonFiles.size, "Misi")
                }
                log("[MISI] $missionCount teks misi diproses.")

                // Naskah tersandi .sl: hanya ubah jika konfigurasi TS_Decode dikenali.
                val scenario = root.findFile("scenario")
                val slFiles = all.filter { it.name?.endsWith(".sl", true) == true }
                if (scenario != null && slFiles.isNotEmpty()) {
                    val key = getScenarioKey(all)
                    if (key == null) log("[NASKAH] TS_Decode tidak ditemukan; .sl tidak diubah.")
                    else {
                        val original = root.findFile("scenario_ori") ?: root.createDirectory("scenario_ori")
                        if (original != null) {
                            if (original.listFiles().isNullOrEmpty()) {
                                copyTreeSaf(scenario, original)
                                log("[NASKAH] Backup dibuat: scenario_ori/")
                            }
                            translateScenarioTree(original, scenario, key, cache)
                        }
                    }
                } else log("[NASKAH] Folder scenario/*.sl tidak ditemukan.")
                log("=== TERJEMAHAN TEKS TERSISA SELESAI ===")
            } catch (e: Exception) { log("[TEKS SISA ERROR] ${e.message}") }
            finally { isRunning = false }
        }
    }


    private fun catatManualGagal(filename: String, texts: List<String>) {
        val current = readTextFile("manual.txt").orEmpty()
        val known = current.lines().filter { it.startsWith("ASLI:") }.map { it.removePrefix("ASLI:").trim() }.toSet()
        val pending = texts.distinct().filter { it.isNotBlank() && it !in known }
        if (pending.isEmpty()) return
        val start = current.lines().count { it.startsWith("### ") } + 1
        val extra = pending.mapIndexed { index, text ->
            "### ${start + index} | $filename\nASLI: $text\nARTI: \n"
        }.joinToString("\n")
        tulisTeksRoot("manual.txt", current.trimEnd() + if (current.isBlank()) extra else "\n\n" + extra)
        log("[MANUAL] ${pending.size} teks gagal ditambahkan ke manual.txt")
    }

    private fun tulisTeksRoot(name: String, content: String) {
        val root = getProjectRoot() ?: return
        val file = root.findFile(name) ?: root.createFile("text/plain", name)
        file?.let { contentResolver.openOutputStream(it.uri, "wt")?.use { out -> out.write(content.toByteArray(Charsets.UTF_8)) } }
    }

    private fun mulaiResetManual() {
        val content = readTextFile("manual.txt")
        if (content == null) { log("[!] manual.txt tidak ditemukan"); return }
        tulisTeksRoot("manual_backup.txt", content)
        tulisTeksRoot("manual.txt", content.lines().joinToString("\n") { if (it.startsWith("ARTI:")) "ARTI: " else it })
        log("[MANUAL] Semua ARTI dikosongkan. Backup: manual_backup.txt")
    }

    private fun mulaiSamakanManual() {
        val content = readTextFile("manual.txt")
        if (content == null) { log("[!] manual.txt tidak ditemukan"); return }
        var asli = ""
        var count = 0
        val updated = content.lines().map { line ->
            when {
                line.startsWith("ASLI:") -> { asli = line.removePrefix("ASLI:").trim(); line }
                line.startsWith("ARTI:") && line.removePrefix("ARTI:").isBlank() && asli.isNotBlank() -> { count++; "ARTI: $asli" }
                else -> line
            }
        }.joinToString("\n")
        tulisTeksRoot("manual.txt", updated)
        log("[MANUAL] $count baris kosong disamakan dengan ASLI.")
    }

    private fun mulaiIsiManual() {
        stopFlag = false
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                val content = readTextFile("manual.txt")
                if (content.isNullOrBlank()) { log("[!] manual.txt kosong/tidak ditemukan"); return@launch }
                if (apiKeys.isEmpty()) loadKeysAndKamus()
                if (apiKeys.isEmpty()) { log("[!] api_keys.txt belum ada atau kosong"); return@launch }
                val lines = content.lines().toMutableList()
                val pending = mutableListOf<Pair<Int, String>>()
                var asli = ""
                lines.forEachIndexed { index, line ->
                    when {
                        line.startsWith("ASLI:") -> asli = line.removePrefix("ASLI:").trim()
                        line.startsWith("ARTI:") && line.removePrefix("ARTI:").isBlank() && asli.isNotBlank() -> pending.add(index to asli)
                    }
                }
                if (pending.isEmpty()) { log("[MANUAL] Tidak ada kolom ARTI kosong."); return@launch }
                val backup = "manual_backup_${System.currentTimeMillis()}.txt"
                tulisTeksRoot(backup, content)
                log("[MANUAL] Backup dibuat: $backup | antrean ${pending.size} teks")
                pending.chunked(8).forEachIndexed { batchIndex, batch ->
                    if (stopFlag) return@forEachIndexed
                    val translated = translateBatch(batch.map { it.second to null })
                    batch.zip(translated).forEach { (entry, result) -> if (result.isNotBlank()) lines[entry.first] = "ARTI: $result" }
                    tulisTeksRoot("manual.txt", lines.joinToString("\n"))
                    setProgress(min((batchIndex + 1) * 8, pending.size), pending.size, "manual.txt")
                }
                log("[MANUAL] Pengisian selesai.")
            } catch (e: Exception) { log("[MANUAL ERROR] ${e.message}") }
            finally { isRunning = false }
        }
    }

    private fun mulaiTerjemahPluginJs() {
        stopFlag = false
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                if (apiKeys.isEmpty()) loadKeysAndKamus()
                if (apiKeys.isEmpty()) { log("[!] api_keys.txt belum ada atau kosong"); return@launch }
                val source = readTextFile("teks_plugin.txt")
                if (source.isNullOrBlank()) { log("[!] teks_plugin.txt tidak ditemukan"); return@launch }
                val entries = source.lines().mapNotNull { line ->
                    val p = line.split(" ||| ", limit = 2)
                    if (p.size == 2 && p[0].startsWith("TX_")) p[0] to p[1] else null
                }
                val output = entries.toMutableList()
                entries.chunked(10).forEachIndexed { index, batch ->
                    if (stopFlag) return@forEachIndexed
                    val results = translateBatch(batch.map { it.second to null })
                    batch.forEachIndexed { i, pair ->
                        val at = output.indexOfFirst { it.first == pair.first }
                        if (at >= 0 && results[i].isNotBlank()) output[at] = pair.first to results[i]
                    }
                    tulisTeksRoot("teks_plugin.txt", output.joinToString("\n") { "${it.first} ||| ${it.second}" })
                    setProgress(min((index + 1) * 10, entries.size), entries.size, "Plugin JS")
                }
                log("[JS] Terjemahan teks_plugin.txt selesai.")
            } catch (e: Exception) { log("[JS ERROR] ${e.message}") }
            finally { isRunning = false }
        }
    }

    private fun mulaiImporPluginJs() {
        stopFlag = false
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val all = mutableListOf<DocumentFile>()
                semuaFile(root, all)
                val plugin = all.firstOrNull { it.name == "CNTL_TranslationOverride.js" }
                if (plugin == null) { log("[!] CNTL_TranslationOverride.js tidak ditemukan"); return@launch }
                val txt = readTextFile("teks_plugin.txt")
                if (txt.isNullOrBlank()) { log("[!] teks_plugin.txt kosong/tidak ditemukan"); return@launch }
                val map = txt.lines().mapNotNull {
                    val p = it.split(" ||| ", limit = 2)
                    if (p.size == 2 && p[0].startsWith("TX_")) p[0] to p[1] else null
                }.toMap()
                if (map.isEmpty()) { log("[!] Format teks_plugin.txt tidak sesuai. Ekstrak ulang."); return@launch }
                val original = bacaFile(plugin) ?: return@launch
                val backup = plugin.parentFile?.findFile(plugin.name + ".bak") ?: plugin.parentFile?.createFile("text/plain", plugin.name + ".bak")
                if (backup != null && bacaFile(backup) == null) contentResolver.openOutputStream(backup.uri)?.use { it.write(original.toByteArray(Charsets.UTF_8)) }
                val regex = Regex("""(["'])(.*?)(?<!\\\\)\\1""")
                var index = 0
                val updated = regex.replace(original) { m ->
                    val key = "TX_${index.toString().padStart(4, '0')}"
                    index++
                    val value = map[key]
                    if (value == null) m.value else {
                        val q = m.groupValues[1]
                        q + value.replace("\\", "\\\\").replace(q, "\\$q") + q
                    }
                }
                contentResolver.openOutputStream(plugin.uri, "wt")?.use { it.write(updated.toByteArray(Charsets.UTF_8)) }
                log("[JS] Impor selesai. Backup: ${plugin.name}.bak")
            } catch (e: Exception) { log("[JS ERROR] ${e.message}") }
            finally { isRunning = false }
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
                ch == '"' && quoted && i + 1 < text.length && text[i + 1] == '"' -> { field.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                ch == ',' && !quoted -> { row.add(field.toString()); field.setLength(0) }
                (ch == '\n' || ch == '\r') && !quoted -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row.add(field.toString()); field.setLength(0); rows.add(row); row = mutableListOf()
                }
                else -> field.append(ch)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
        return rows
    }

    private fun encodeCsv(rows: List<List<String>>): String = rows.joinToString("\r\n") { row ->
        row.joinToString(",") { v ->
            if (v.contains(',') || v.contains('"') || v.contains('\n') || v.contains('\r')) "\"" + v.replace("\"", "\"\"") + "\"" else v
        }
    } + "\r\n"


    private fun pasangCsvKeGame() {
        val root = getProjectRoot() ?: return
        val source = root.findFile("hasil_csv")?.findFile("game_messages.csv")
        val target = root.findFile("game_messages.csv")
        if (source == null || target == null) { log("[CSV] Hasil atau file game_messages.csv asli tidak ditemukan."); return }
        AlertDialog.Builder(this).setTitle("Pasang CSV")
            .setMessage("Timpa game_messages.csv dengan hasil terjemahan? File asli akan dicadangkan sebagai game_messages.csv.asli.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Pasang") { _, _ ->
                try {
                    val backup = root.findFile("game_messages.csv.asli") ?: root.createFile("text/csv", "game_messages.csv.asli")
                    if (backup != null && bacaFile(backup) == null) {
                        val bytes = contentResolver.openInputStream(target.uri)?.use { it.readBytes() }
                        if (bytes != null) contentResolver.openOutputStream(backup.uri)?.use { it.write(bytes) }
                    }
                    val bytes = contentResolver.openInputStream(source.uri)?.use { it.readBytes() }
                    if (bytes != null) contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) }
                    log("[CSV] Hasil dipasang. Backup: game_messages.csv.asli")
                } catch (e: Exception) { log("[CSV ERROR] ${e.message}") }
            }.show()
    }

    private fun pulihkanCsvAsli() {
        try {
            val root = getProjectRoot() ?: return
            val backup = root.findFile("game_messages.csv.asli")
            val target = root.findFile("game_messages.csv")
            if (backup == null || target == null) { log("[CSV] Backup asli tidak ditemukan."); return }
            val bytes = contentResolver.openInputStream(backup.uri)?.use { it.readBytes() } ?: return
            contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) }
            log("[CSV] File asli berhasil dipulihkan.")
        } catch (e: Exception) { log("[CSV ERROR] ${e.message}") }
    }

    private fun cekCsvKepanjangan() {
        try {
            val root = getProjectRoot() ?: return
            val file = root.findFile("hasil_csv")?.findFile("game_messages.csv")
            if (file == null) { log("[CSV] Hasil CSV belum tersedia."); return }
            val rows = parseCsv(bacaFile(file) ?: return)
            if (rows.isEmpty()) return
            val col = rows[0].indexOf("en")
            if (col < 0) { log("[CSV] Kolom en tidak ditemukan."); return }
            val longRows = rows.drop(1).filter { row -> (row.getOrNull(col)?.count { it == '\n' } ?: 0) >= 4 }
            simpanLaporan("dialog_kepanjangan.txt", longRows.joinToString("\n\n") { row ->
                "${row.getOrNull(3).orEmpty()}\n${row.getOrNull(col).orEmpty()}"
            })
            log("[CSV] ${longRows.size} teks lebih dari 4 baris. Laporan: dialog_kepanjangan.txt")
        } catch (e: Exception) { log("[CSV ERROR] ${e.message}") }
    }

    private fun mulaiTranslateCsv() {
        stopFlag = false
        if (isRunning || projectUri == null) return
        isRunning = true
        scope.launch {
            try {
                if (apiKeys.isEmpty()) loadKeysAndKamus()
                if (apiKeys.isEmpty()) { log("[CSV] api_keys.txt belum ada atau kosong"); return@launch }
                val root = getProjectRoot() ?: return@launch
                val file = root.findFile("game_messages.csv")
                if (file == null) { log("[CSV] game_messages.csv tidak ditemukan di folder utama"); return@launch }
                val rows = parseCsv(bacaFile(file) ?: return@launch).map { it.toMutableList() }.toMutableList()
                if (rows.isEmpty()) { log("[CSV] File kosong"); return@launch }
                val col = rows[0].indexOf("en")
                if (col < 0) { log("[CSV] Kolom 'en' tidak ditemukan"); return@launch }
                val texts = rows.drop(1).mapNotNull { it.getOrNull(col) }.filter { it.isNotBlank() && POLA_KODE_RPGM.replace(it, "").isNotBlank() }.distinct()
                val cache = mutableMapOf<String, String>()
                texts.chunked(25).forEachIndexed { index, batch ->
                    if (stopFlag) return@forEachIndexed
                    val translated = translateBatch(batch.map { it to 62 })
                    batch.zip(translated).forEach { (a, b) -> if (b.isNotBlank()) cache[a] = b }
                    setProgress(min((index + 1) * 25, texts.size), texts.size, "CSV")
                }
                rows.drop(1).forEach { r -> if (r.size > col) cache[r[col]]?.let { r[col] = it } }
                val folder = root.findFile("hasil_csv") ?: root.createDirectory("hasil_csv")
                val out = folder?.findFile("game_messages.csv") ?: folder?.createFile("text/csv", "game_messages.csv")
                if (out != null) contentResolver.openOutputStream(out.uri, "wt")?.use { it.write(encodeCsv(rows).toByteArray(Charsets.UTF_8)) }
                log("[CSV] Selesai. ${cache.size} teks diterjemahkan ke hasil_csv/game_messages.csv")
            } catch (e: Exception) { log("[CSV ERROR] ${e.message}") }
            finally { isRunning = false }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
