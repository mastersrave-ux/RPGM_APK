package com.ujang.rpgmkotlin

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Membuat runtime penerjemahan tanpa mengambil dependensi dari Activity. */
internal class TranslationRuntimeFactory(context: Context) {
    private val appContext = context.applicationContext
    private val storage = ProjectStorage(appContext)
    private val gson = Gson()
    private val runtimeState = TranslationRuntimeState(appContext)
    private fun models(): List<String> {
        val p = appContext.getSharedPreferences("gemini_model_settings", Context.MODE_PRIVATE)
        return listOf(p.getString("primary_model", "gemini-3.5-flash-lite").orEmpty(), p.getString("backup_model", "gemini-3.1-flash-lite").orEmpty()).map { it.trim().removePrefix("models/") }.filter { it.isNotBlank() }.distinct()
    }
    private val style = """
        Terjemahkan ke Bahasa Indonesia yang natural, luwes, tidak kaku, dan mudah dimengerti.
        Terjemahkan makna kalimat secara utuh, jangan kata per kata.
        Sesuaikan nada dengan genre, situasi, dan watak pembicara.
        Gunakan kata ganti yang konsisten: aku/kamu untuk akrab, saya/Anda untuk formal.
        Kata 'master' sebagai panggilan kepada majikan atau pemilik menjadi 'tuan';
        jika jelas berarti pengajar atau pelatih, menjadi 'guru'.
        Pertahankan emosi: terkejut, panik, takut, marah, malu, sedih, atau gembira harus terasa.
        Gagap ditulis mengikuti kata hasil terjemahan, misalnya 'I-I can\'t' menjadi 'A-aku nggak bisa'.
        Pertahankan elipsis, tanda seru, tanda tanya, dan suara yang dipanjangkan sesuai intensitas aslinya.
        Ganti seruan asing dengan seruan Indonesia yang wajar (misalnya 'Eh?!', 'Hah?!', 'Astaga!', 'Kyaa!').
        Jangan menerjemahkan nama karakter.
    """.trimIndent()
    private val codePattern = Regex(
        """(\\ [Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})""".replace(" ", "")
    )

    fun createJsonWorker(
        onLog: (String) -> Unit,
        onProgress: (Int, Int, String) -> Unit,
        onComplete: () -> Unit
    ): JsonTranslationWorker {
        val keys = storage.readTextFile("api_keys.txt").orEmpty().lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("MASUKKAN_") }
            .toMutableList()
        if (keys.isEmpty()) throw IllegalStateException("api_keys.txt kosong atau tidak ditemukan. Periksa file di folder utama proyek.")

        val dictionary = mutableMapOf<String, String>()
        storage.readTextFile("kamus.txt")?.lines()?.forEach { line ->
            if ("=" in line && !line.trimStart().startsWith("#")) {
                val parts = line.split("=", limit = 2)
                if (parts.size == 2) {
                    val key = parts[0].trim()
                    val value = parts[1].trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) dictionary[key] = value
                }
            }
        }

        val characterNames = mutableSetOf<String>()
        val actors = storage.gameFolder("data")?.findFile("Actors.json")
        if (actors != null) {
            val actorJson = storage.readText(actors)
            if (!actorJson.isNullOrBlank()) runCatching {
                val parsed = JsonParser.parseString(actorJson)
                if (parsed.isJsonArray) parsed.asJsonArray.forEach { element ->
                    if (element.isJsonObject) {
                        element.asJsonObject.get("name")?.asString?.trim()
                            ?.takeIf { it.isNotEmpty() }?.let(characterNames::add)
                    }
                }
            }.onFailure { onLog("[KONFIGURASI] Gagal membaca Actors.json: ${it.message}") }
        }

        onLog("[KONFIGURASI] ${keys.size} API key dimuat (nilai key tidak dicatat).")
        onLog("[KONFIGURASI] ${dictionary.size} entri kamus dan ${characterNames.size} nama karakter dimuat.")

        val contextHistory = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
        val engine = TranslationEngine(
            modelsProvider = ::models,
            DELAY_MS = 3000L,
            GAYA = style,
            apiKeys = keys,
            kamus = dictionary,
            namaKarakter = characterNames,
            konteks = contextHistory,
            client = client,
            gson = gson,
            amankanKode = ::protectCodes,
            pulihkanKode = ::restoreCodes,
            kodeLengkap = ::hasAllCodes,
            rapikanHasil = ::cleanTranslation,
            log = onLog
        )
        val options = appContext.getSharedPreferences("translation_options", Context.MODE_PRIVATE)
        val faceWidth = options.getInt("face_width", 62)
        val plainWidth = options.getInt("plain_width", 76)
        val collector = RpgmTargetCollector()
        val failureStore = ManualFailureStore(storage, onLog)

        return JsonTranslationWorker(
            context = appContext,
            storage = storage,
            engine = engine,
            collector = collector,
            gson = gson,
            manualFailures = failureStore,
            contextHistory = contextHistory,
            stopRequested = { runtimeState.stopRequested },
            onLog = onLog,
            onProgress = onProgress,
            onComplete = onComplete,
            modelName = { models().firstOrNull() ?: "model Gemini tidak dikonfigurasi" },
            faceWidth = faceWidth,
            plainWidth = plainWidth,
            batchSize = 10,
            contextLimit = 5
        )
    }

    fun createCsvWorker(
        onLog: (String) -> Unit,
        onProgress: (Int, Int, String) -> Unit,
        onComplete: () -> Unit
    ): CsvTranslationWorker {
        val keys = storage.readTextFile("api_keys.txt").orEmpty().lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("MASUKKAN_") }
            .toMutableList()
        if (keys.isEmpty()) throw IllegalStateException("api_keys.txt kosong atau tidak ditemukan. Periksa file di folder utama proyek.")
        val dictionary = mutableMapOf<String, String>()
        storage.readTextFile("kamus.txt")?.lines()?.forEach { line ->
            if ("=" in line && !line.trimStart().startsWith("#")) {
                val parts = line.split("=", limit = 2)
                if (parts.size == 2) {
                    val key = parts[0].trim()
                    val value = parts[1].trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) dictionary[key] = value
                }
            }
        }
        val characterNames = mutableSetOf<String>()
        val actors = storage.gameFolder("data")?.findFile("Actors.json")
        if (actors != null) {
            val actorJson = storage.readText(actors)
            if (!actorJson.isNullOrBlank()) runCatching {
                val parsed = JsonParser.parseString(actorJson)
                if (parsed.isJsonArray) parsed.asJsonArray.forEach { element ->
                    if (element.isJsonObject) {
                        element.asJsonObject.get("name")?.asString?.trim()
                            ?.takeIf { it.isNotEmpty() }?.let(characterNames::add)
                    }
                }
            }.onFailure { onLog("[KONFIGURASI] Gagal membaca Actors.json: ${it.message}") }
        }
        onLog("[KONFIGURASI] ${keys.size} API key dimuat (nilai key tidak dicatat).")
        onLog("[KONFIGURASI] ${dictionary.size} entri kamus dan ${characterNames.size} nama karakter dimuat.")
        val contextHistory = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
        val engine = TranslationEngine(
            modelsProvider = ::models,
            DELAY_MS = 3000L,
            GAYA = style,
            apiKeys = keys,
            kamus = dictionary,
            namaKarakter = characterNames,
            konteks = contextHistory,
            client = client,
            gson = gson,
            amankanKode = ::protectCodes,
            pulihkanKode = ::restoreCodes,
            kodeLengkap = ::hasAllCodes,
            rapikanHasil = ::cleanTranslation,
            log = onLog
        )
        return CsvTranslationWorker(
            storage = storage,
            engine = engine,
            stopRequested = { runtimeState.stopRequested },
            onLog = onLog,
            onProgress = onProgress,
            onComplete = onComplete
        )
    }

    private fun protectCodes(text: String): Pair<String, List<String>> {
        val codes = mutableListOf<String>()
        val protected = codePattern.replace(text) { match ->
            codes.add(match.value)
            "[[KODE_${codes.lastIndex}]]"
        }
        return protected to codes
    }

    private fun restoreCodes(text: String, codes: List<String>): String {
        var result = text
        codes.forEachIndexed { index, code ->
            val token = Regex("""\[\[\s*KODE_$index\s*\]\]""", RegexOption.IGNORE_CASE)
            result = token.replace(result, code)
        }
        return result
    }

    private fun hasAllCodes(text: String, codes: List<String>): Boolean =
        codes.indices.all { index ->
            Regex("""\[\[\s*KODE_$index\s*\]\]""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        }

    private fun cleanTranslation(original: String, translated: String, maxWidth: Int?): String {
        var result = translated.trim()
        if (result.startsWith("```") && result.endsWith("```")) {
            val lines = result.lines()
            if (lines.size >= 3) result = lines.subList(1, lines.size - 1).joinToString("\n").trim()
        }
        result = Regex("""\[\[\s*KODE_\d+\s*\]\]""", RegexOption.IGNORE_CASE).replace(result, "")
        if (result.isBlank()) return original
        if (maxWidth != null) result = wrapLines(result, maxWidth)
        return result
    }

    private fun wrapLines(text: String, maxWidth: Int): String {
        val result = mutableListOf<String>()
        for (paragraph in text.split("\n")) {
            val plain = codePattern.replace(paragraph, "")
            if (plain.length <= maxWidth) {
                result.add(paragraph)
                continue
            }
            val line = mutableListOf<String>()
            var visualLength = 0
            for (word in paragraph.split(" ")) {
                val wordLength = codePattern.replace(word, "").length
                val space = if (line.isEmpty()) 0 else 1
                if (visualLength + space + wordLength <= maxWidth) {
                    line.add(word)
                    visualLength += space + wordLength
                } else {
                    if (line.isNotEmpty()) result.add(line.joinToString(" "))
                    line.clear()
                    line.add(word)
                    visualLength = wordLength
                }
            }
            if (line.isNotEmpty()) result.add(line.joinToString(" "))
        }
        return result.joinToString("\n")
    }
}
