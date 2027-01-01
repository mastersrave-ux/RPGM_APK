package com.ujang.rpgmkotlin

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException

/** Pekerja CSV tanpa ketergantungan Activity; cache dan hasil diverifikasi sebelum dianggap aman. */
internal class CsvTranslationWorker(
    private val storage: ProjectStorage,
    private val engine: TranslationEngine,
    private val stopRequested: () -> Boolean,
    private val onLog: (String) -> Unit,
    private val onProgress: (Int, Int, String) -> Unit,
    private val onComplete: () -> Unit
) {
    suspend fun run() {
        try {
            val root = storage.root() ?: throw IllegalStateException("Folder proyek tidak tersedia.")
            val file = root.findFile("game_messages.csv")
                ?: throw IllegalStateException("game_messages.csv tidak ditemukan di folder utama.")
            val csvText = storage.readText(file)
                ?: throw IllegalStateException("game_messages.csv tidak dapat dibaca.")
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
                .filter { it.isNotBlank() && RPGM_CODE_PATTERN.replace(it, "").isNotBlank() }
                .distinct()

            // Pulihkan cache lama jika proses sebelumnya mati saat pergantian file SAF.
            storage.recoverBackup(root, "cache_csv_android.json")
            val cache = mutableMapOf<String, String>()
            storage.readTextFile("cache_csv_android.json")?.let { saved ->
                try {
                    JsonParser.parseString(saved).asJsonObject.entrySet().forEach { entry ->
                        if (entry.value.isJsonPrimitive && entry.value.asJsonPrimitive.isString) {
                            cache[entry.key] = entry.value.asString
                        }
                    }
                } catch (e: Exception) {
                    onLog("[CSV] Cache tidak dapat dibaca; mulai cache baru: ${e.message}")
                }
            }

            val texts = allTexts.filter { it !in cache }
            onLog("[CSV] Teks baru/perlu dicoba ulang: ${texts.size} | cache: ${cache.size}")
            val batches = texts.chunked(25)
            for ((index, batch) in batches.withIndex()) {
                if (stopRequested()) break
                val translated = engine.translateBatch(batch.map { it to 62 })
                batch.zip(translated).forEach { (original, result) ->
                    if (result.isNotBlank() && result != original) cache[original] = result
                }
                if (!storage.writeTextFile(root, "cache_csv_android.json", Gson().toJson(cache))) {
                    throw IllegalStateException("Cache CSV gagal disimpan/diverifikasi. Proses dihentikan agar batch ini tidak dianggap aman untuk dilanjutkan.")
                }
                val current = minOf((index + 1) * 25, texts.size)
                onProgress(current, texts.size, "CSV")
            }

            val stopped = stopRequested()
            rows.drop(1).forEach { row ->
                if (row.size > col) cache[row[col]]?.let { row[col] = it }
            }
            val outputFolder = storage.findOrCreateFolder("hasil_csv")
                ?: throw IllegalStateException("Gagal membuat folder hasil_csv.")
            val bytes = encodeCsv(rows).toByteArray(Charsets.UTF_8)
            storage.writeVerifiedReplace(outputFolder, "game_messages.csv", bytes)

            if (stopped) {
                onLog("[CSV] Dihentikan. Hasil parsial disimpan dan diverifikasi di hasil_csv/game_messages.csv")
            } else {
                onLog("[CSV] Selesai. Hasil disimpan dan diverifikasi di hasil_csv/game_messages.csv")
                onComplete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onLog("[CSV ERROR] ${e.message ?: e.javaClass.simpleName}")
            throw e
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
        row.joinToString(",") { value ->
            if (value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')) {
                "\"" + value.replace("\"", "\"\"") + "\""
            } else value
        }
    } + "\r\n"

    companion object {
        private val RPGM_CODE_PATTERN = Regex(
            """(\\ [Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})""".replace(" ", "")
        )
    }
}
