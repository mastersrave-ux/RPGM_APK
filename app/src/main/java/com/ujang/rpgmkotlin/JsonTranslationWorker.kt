package com.ujang.rpgmkotlin

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlin.math.min

/**
 * Worker JSON RPG Maker yang bebas dari Activity dan komponen UI.
 * Semua akses UI dikirim melalui callback; penyimpanan/checkpoint memakai ProjectStorage.
 */
internal class JsonTranslationWorker(
    context: Context,
    private val storage: ProjectStorage,
    private val engine: TranslationEngine,
    private val collector: RpgmTargetCollector,
    private val gson: Gson,
    private val manualFailures: ManualFailureStore,
    private val contextHistory: MutableList<String>,
    private val stopRequested: () -> Boolean,
    private val onLog: (String) -> Unit,
    private val onProgress: (Int, Int, String) -> Unit,
    private val onComplete: () -> Unit,
    private val modelName: () -> String,
    private val faceWidth: Int,
    private val plainWidth: Int,
    private val batchSize: Int = 10,
    private val contextLimit: Int = 5
) {
    private val appContext = context.applicationContext
    private val checkpointPrefs = appContext.getSharedPreferences("translation_checkpoint", Context.MODE_PRIVATE)

    suspend fun run() = withContext(Dispatchers.IO) {
        val dataFolder = storage.gameFolder("data")
            ?: throw IllegalStateException("Folder data/ atau www/data/ tidak ditemukan.")
        val outputFolder = storage.findOrCreateFolder("hasil")
            ?: throw IllegalStateException("Folder hasil tidak dapat dibuat.")
        val checkpointFolder = storage.findOrCreateFolder("temp_checkpoint")
            ?: throw IllegalStateException("Folder temp_checkpoint tidak bisa dibuat.")
        val files = dataFolder.listFiles()
            ?.filter { it.isFile && it.name?.endsWith(".json", true) == true }
            ?.sortedBy { it.name } ?: emptyList()
        if (files.isEmpty()) {
            throw IllegalStateException("Tidak ada file JSON di folder data/.")
        }

        onLog("=== Mulai Translate | ${files.size} file | Model ${modelName()} ===")
        onLog("Rasio: Widescreen ($faceWidth / $plainWidth)")
        for ((fileIndex, file) in files.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (stopRequested()) break
            val name = file.name ?: continue
            onProgress(fileIndex + 1, files.size, "File: $name")
            // Pulihkan backup SAF yang mungkin tertinggal jika proses mati
            // di antara pengamanan file lama dan pemasangan file baru.
            storage.recoverBackup(outputFolder, name)
            storage.recoverBackup(checkpointFolder, name)
            storage.recoverBackup(checkpointFolder, "$name.state")
            val existingOutput = outputFolder.findFile(name)
            if (existingOutput != null) {
                // Jangan melewati file hasil hanya karena namanya sudah ada:
                // proses bisa terputus saat provider SAF menulis file. Pastikan
                // hasil yang ada masih berupa JSON utuh sebelum dianggap selesai.
                val existingText = storage.readText(existingOutput)
                val validExistingOutput = !existingText.isNullOrBlank() &&
                    JsonDepthValidator.isSafe(existingText, 128) &&
                    runCatching { JsonParser.parseString(existingText) }.isSuccess
                if (validExistingOutput) {
                    onLog("[LEWATI] $name (hasil JSON sudah ada dan valid)")
                    continue
                }
                onLog("[PEMULIHAN] Hasil $name ditemukan tetapi kosong/rusak/tidak valid. File akan diproses ulang dari sumber; file lama diamankan sebagai backup saat hasil baru dipasang.")
            }

            val checkpoint = checkpointFolder.findFile(name)
            val stateFile = if (checkpoint != null) checkpointFolder.findFile("$name.state") else null
            val inputFile = checkpoint ?: file
            if (inputFile.length() > 32_000_000L) {
                onLog("[!] Lewati $name (JSON/checkpoint lebih dari 32 MB; file asli tidak diubah)")
                continue
            }
            val jsonText = storage.readText(inputFile)
            if (jsonText.isNullOrBlank()) {
                onLog("[!] Gagal membaca $name")
                continue
            }
            if (!JsonDepthValidator.isSafe(jsonText, 128)) {
                onLog("[!] Lewati $name: struktur JSON melebihi 128 tingkat atau tidak seimbang.")
                continue
            }
            val data = try {
                JsonParser.parseString(jsonText)
            } catch (e: Exception) {
                onLog("[!] Gagal parse $name: ${e.message}")
                continue
            }

            var targets = collector.collect(name, data, faceWidth, plainWidth, ::wrapText)
            val failedTexts = mutableListOf<String>()
            if (targets.isEmpty()) {
                writeJson(outputFolder, name, data)
                checkpoint?.delete()
                stateFile?.delete()
                continue
            }

            val projectUri = storage.root()?.uri?.toString().orEmpty()
            val prefKey = "idx_" + (projectUri + "|" + name).hashCode().toUInt().toString(16)
            val stateText = stateFile?.let { storage.readText(it)?.trim() }
            val savedIndex = if (checkpoint != null) {
                val parts = stateText?.split("|")
                val parsedIndex = parts?.getOrNull(0)?.toIntOrNull()
                val savedHash = parts?.getOrNull(1)
                val currentHash = sha256(jsonText)
                if (parsedIndex != null && savedHash != null && savedHash == currentHash) {
                    parsedIndex
                } else {
                    onLog(
                        if (stateText?.contains("|") == true)
                            "[CHECKPOINT] $name: identitas isi checkpoint tidak cocok/tidak valid; mulai dari 0 agar tidak ada teks terlewati."
                        else
                            "[CHECKPOINT] $name: format checkpoint lama belum memiliki verifikasi isi; mulai dari 0 agar tidak ada teks terlewati."
                    )
                    0
                }
            } else {
                if (checkpointPrefs.contains(prefKey)) checkpointPrefs.edit().remove(prefKey).commit()
                null
            }
            val validIndex = savedIndex != null && savedIndex in 0..targets.size
            if (checkpoint != null && savedIndex != null && !validIndex) {
                onLog("[CHECKPOINT] Indeks $name tidak valid; mulai ulang dari teks pertama agar tidak ada teks yang terlewati.")
            }
            var index = if (validIndex) savedIndex!! else 0
            onLog("[PROSES] $name | ${targets.size} teks | lanjut dari $index")

            while (index < targets.size) {
                currentCoroutineContext().ensureActive()
                if (stopRequested()) break
                val end = min(index + batchSize, targets.size)
                val batch = targets.subList(index, end)
                val translated = engine.translateBatch(batch.map { it.teks to it.lebar }, failedTexts)
                batch.zip(translated).forEach { (target, result) -> target.apply(result) }

                if (failedTexts.isNotEmpty()) {
                    if (!manualFailures.append(name, failedTexts)) {
                        throw IllegalStateException("Daftar teks gagal untuk $name tidak dapat disimpan ke manual.txt. Checkpoint dipertahankan; periksa ruang dan izin penyimpanan lalu coba lagi.")
                    }
                    failedTexts.clear()
                }
                contextHistory.addAll(translated.filter { it.isNotBlank() })
                while (contextHistory.size > contextLimit) contextHistory.removeAt(0)

                // Segarkan target setelah mutasi JSON agar closure untuk batch
                // berikutnya mengacu pada struktur terbaru. Baris tambahan code 401
                // tetap menjadi satu kelompok target, jadi indeks tetap memakai end.
                targets = collector.collect(name, data, faceWidth, plainWidth, ::wrapText)
                index = end

                writeJson(checkpointFolder, name, data)
                val savedCheckpoint = checkpointFolder.findFile(name)
                    ?: throw IllegalStateException("File checkpoint $name tidak ditemukan setelah disimpan.")
                val checkpointText = storage.readText(savedCheckpoint)
                    ?: throw IllegalStateException("Isi checkpoint $name tidak dapat dibaca untuk verifikasi identitas.")
                val checkpointState = "$index|${sha256(checkpointText)}"
                if (!storage.writeCheckpointIndex(checkpointFolder, "$name.state", checkpointState)) {
                    throw IllegalStateException("Indeks/identitas checkpoint $name gagal disimpan ke temp_checkpoint pada teks $index. Checkpoint JSON dipertahankan; proses dihentikan agar posisi tidak hilang.")
                }
                if (!checkpointPrefs.edit().putInt(prefKey, index).commit()) {
                    throw IllegalStateException("Indeks checkpoint $name gagal disimpan ke penyimpanan internal aplikasi pada teks $index.")
                }
                onLog("[CHECKPOINT] $name tersimpan pada teks $index (file .state + cadangan internal).")
                onProgress(index, targets.size, "$name • $index/${targets.size}")
            }

            if (stopRequested()) {
                onLog("[CHECKPOINT] $name tersimpan di temp_checkpoint pada teks $index/${targets.size}")
                break
            }
            writeJson(outputFolder, name, data)
            checkpointFolder.findFile(name)?.delete()
            checkpointFolder.findFile("$name.state")?.delete()
            checkpointPrefs.edit().remove(prefKey).commit()
            onLog("[SELESAI] $name")
        }

        if (stopRequested()) {
            onLog("=== Proses dihentikan. Jalankan lagi untuk melanjutkan dari checkpoint. ===")
        } else {
            onLog("=== SEMUA PROSES SELESAI ===")
            onComplete()
        }
    }

    private fun sha256(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun writeJson(folder: DocumentFile, name: String, data: JsonElement) {
        storage.writeVerifiedReplace(folder, name, gson.toJson(data).toByteArray(Charsets.UTF_8))
    }

    private val codePattern = Regex(
        """(\\ [Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})""".replace(" ", "")
    )

    private fun wrapText(text: String, maxWidth: Int): String {
        val result = mutableListOf<String>()
        for (paragraph in text.split("\n")) {
            val plain = codePattern.replace(paragraph, "")
            if (plain.length <= maxWidth) {
                result.add(paragraph)
                continue
            }
            val words = paragraph.split(" ")
            val line = mutableListOf<String>()
            var visualLength = 0
            for (word in words) {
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
