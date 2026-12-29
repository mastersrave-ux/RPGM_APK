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
            setPadding(24)
        }

        // Header
        root.addView(TextView(this).apply {
            text = "RPGM All-in-One Suite Kotlin"
            textSize = 20f
            setPadding(0, 0, 0, 16)
        })

        // Tombol Pilih Folder
        btnPilihFolder = Button(this).apply {
            text = "Pilih Folder Proyek"
            setOnClickListener { openTreeLauncher.launch(null) }
        }
        root.addView(btnPilihFolder)

        // Tombol aksi
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnTranslate = Button(this).apply {
            text = "Mulai Translate"
            setOnClickListener { mulaiTranslate() }
        }
        btnRapikan = Button(this).apply {
            text = "Rapikan Baris"
            setOnClickListener { mulaiRapikan() }
        }
        btnPasang = Button(this).apply {
            text = "Pasang Manual"
            setOnClickListener { mulaiPasangManual() }
        }
        btnStop = Button(this).apply {
            text = "Hentikan"
            setOnClickListener { stopFlag = true }
        }

        buttonRow.addView(btnTranslate)
        buttonRow.addView(btnRapikan)
        buttonRow.addView(btnPasang)
        buttonRow.addView(btnStop)
        root.addView(buttonRow)

        // Fitur tambahan: pemindaian dan pencarian proyek
        val toolsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        toolsRow.addView(Button(this).apply {
            text = "Scan Sisa Inggris"
            setOnClickListener { mulaiScanSisa() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        toolsRow.addView(Button(this).apply {
            text = "Ekstrak Plugin JS"
            setOnClickListener { mulaiEkstrakPluginJs() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        toolsRow.addView(Button(this).apply {
            text = "Cari Teks"
            setOnClickListener { dialogCariTeks() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(toolsRow)

        // Progress
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        root.addView(progressBar)

        statusText = TextView(this).apply {
            text = "Siap • Pilih Folder Proyek dulu"
            setPadding(0, 8, 0, 8)
        }
        root.addView(statusText)

        // Log
        logBox = TextView(this).apply {
            textSize = 12f
            setPadding(8)
            setBackgroundColor(0xFF1E1E1E.toInt())
            setTextColor(0xFFEEEEEE.toInt())
        }
        val scroll = ScrollView(this).apply {
            addView(logBox)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(scroll)

        setContentView(root)

        // Coba load URI terakhir (opsional, bisa ditambah SharedPreferences nanti)
        log("=== RPGM All-in-One Suite Kotlin siap ===")
        log("Default rasio: Widescreen (62/76)")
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
                                while (baris.size < grup.size) {
                                    // pad
                                }
                                grup.forEachIndexed { idx, c ->
                                    val p = c.getAsJsonArray("parameters")
                                    if (p != null && p.size() > 0) {
                                        // replace
                                        val newParams = JsonArray()
                                        newParams.add(if (idx < baris.size) baris[idx] else "")
                                        // keep other params if any
                                        for (k in 1 until p.size()) newParams.add(p[k])
                                        c.add("parameters", newParams)
                                    }
                                }
                            })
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
                    if (ev.isJsonObject) {
                        ev.asJsonObject.getAsJsonArray("list")?.let {
                            kumpulkanTargetEventList(it, targets)
                        }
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
        val ckptFolder = findOrCreateFolder("temp_checkpoint")

        val files = dataFolder.listFiles()
            ?.filter { it.isFile && it.name?.endsWith(".json") == true }
            ?.sortedBy { it.name }
            ?: emptyList()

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

            // Skip jika sudah ada di hasil
            if (hasilFolder.findFile(name) != null) {
                log("[LEWATI] $name (sudah ada di hasil)")
                continue
            }

            log("\n[PROSES] $name")

            val jsonText = contentResolver.openInputStream(file.uri)?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            } ?: continue

            val data = try {
                JsonParser.parseString(jsonText)
            } catch (e: Exception) {
                log("[!] Gagal parse $name")
                continue
            }

            val targets = kumpulkanSemuaTarget(name, data)
            log("${targets.size} teks perlu diterjemahkan")

            if (targets.isEmpty()) {
                // salin saja
                writeJsonToHasil(hasilFolder, name, data)
                continue
            }

            var idx = 0
            while (idx < targets.size) {
                if (stopFlag) break
                val end = min(idx + UKURAN_BATCH, targets.size)
                val batch = targets.subList(idx, end)
                val items = batch.map { it.teks to it.lebar }

                val hasilBatch = translateBatch(items)

                batch.zip(hasilBatch).forEach { (target, hasil) ->
                    target.apply(hasil)
                }

                // update konteks
                konteks.addAll(hasilBatch.filter { it.isNotBlank() })
                while (konteks.size > JUMLAH_KONTEKS) konteks.removeAt(0)

                idx = end
                setProgress(idx, targets.size, "$name • $idx/${targets.size}")
            }

            writeJsonToHasil(hasilFolder, name, data)
            log("[SELESAI] $name")
        }

        log("=== SEMUA PROSES SELESAI ===")
        Toast.makeText(this@MainActivity, "Translate selesai", Toast.LENGTH_LONG).show()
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
                val polaInggris = Regex("\\b(the|and|you|your|this|that|what|where|when|have|with|will|don't|can't|please|sorry)\\b", RegexOption.IGNORE_CASE)
                files.forEachIndexed { index, file ->
                    if (stopFlag) return@forEachIndexed
                    val name = file.name ?: return@forEachIndexed
                    if (!(name.endsWith(".json", true) || name.endsWith(".js", true) || name.endsWith(".csv", true) || name.endsWith(".txt", true))) return@forEachIndexed
                    val content = bacaFile(file) ?: return@forEachIndexed
                    val rel = name
                    content.lines().forEachIndexed { lineIndex, line ->
                        if (polaInggris.containsMatchIn(line) && line.trim().length >= 8) {
                            hasil.add("$rel | baris ${lineIndex + 1} | ${line.trim().take(180)}")
                        }
                    }
                    setProgress(index + 1, files.size, "Scan: $name")
                }
                val report = "=== LAPORAN SCAN TEKS BERPOTENSI INGGRIS ===\\n" + hasil.joinToString("\\n")
                simpanLaporan("laporan_scan_android.txt", report)
                log("=== Scan selesai: ${hasil.size} baris kandidat ===")
                Toast.makeText(this@MainActivity, "Scan selesai: ${hasil.size} temuan", Toast.LENGTH_LONG).show()
            } finally {
                isRunning = false
            }
        }
    }

    private fun mulaiEkstrakPluginJs() {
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
                val literal = Regex("""(["'])(.*?)(?<!\\\\)\\1""")
                files.filter { it.name?.endsWith(".js", true) == true }.forEach { file ->
                    val text = bacaFile(file) ?: return@forEach
                    text.lines().forEachIndexed { index, line ->
                        val trimmed = line.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) return@forEachIndexed
                        literal.findAll(line).forEach { match ->
                            val value = match.groupValues[2].trim()
                            if (value.contains(' ') && value.length >= 4) {
                                output.add("### ${file.name} | baris ${index + 1}\\nASLI: $value\\nARTI: ")
                            }
                        }
                    }
                }
                simpanLaporan("teks_plugin.txt", output.joinToString("\\n"))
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
        if (isRunning) return
        isRunning = true
        scope.launch {
            try {
                val root = getProjectRoot() ?: return@launch
                val files = mutableListOf<DocumentFile>()
                semuaFile(root, files)
                val hasil = mutableListOf<String>()
                files.forEachIndexed { index, file ->
                    if (stopFlag) return@forEachIndexed
                    val name = file.name ?: return@forEachIndexed
                    if (!(name.endsWith(".json", true) || name.endsWith(".js", true) || name.endsWith(".csv", true) || name.endsWith(".txt", true) || name.endsWith(".html", true))) return@forEachIndexed
                    val content = bacaFile(file) ?: return@forEachIndexed
                    content.lines().forEachIndexed { lineIndex, line ->
                        if (line.contains(query, ignoreCase = true)) {
                            hasil.add("$name | baris ${lineIndex + 1} | ${line.trim().take(200)}")
                        }
                    }
                    setProgress(index + 1, files.size, "Cari: $name")
                }
                simpanLaporan("hasil_pencarian.txt", "Kata kunci: $query\\n\\n" + hasil.joinToString("\\n"))
                log("Pencarian selesai: ${hasil.size} temuan")
            } finally {
                isRunning = false
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
