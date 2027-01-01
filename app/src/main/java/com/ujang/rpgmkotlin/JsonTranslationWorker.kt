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
        val dataFolder = storage.gameFolder("data") ?: run {
            onLog("[!] Folder data/ atau www/data/ tidak ditemukan")
            return@withContext
        }
        val outputFolder = storage.findOrCreateFolder("hasil") ?: run {
            onLog("[!] Folder hasil tidak dapat dibuat")
            return@withContext
        }
        val checkpointFolder = storage.findOrCreateFolder("temp_checkpoint") ?: run {
            onLog("[!] Folder temp_checkpoint tidak bisa dibuat")
            return@withContext
        }
        val files = dataFolder.listFiles()
            ?.filter { it.isFile && it.name?.endsWith(".json", true) == true }
            ?.sortedBy { it.name } ?: emptyList()
        if (files.isEmpty()) {
            onLog("[!] Tidak ada file JSON di folder data/")
            return@withContext
        }

        onLog("=== Mulai Translate | ${files.size} file | Model ${modelName()} ===")
        onLog("Rasio: Widescreen ($faceWidth / $plainWidth)")
        for ((fileIndex, file) in files.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (stopRequested()) break
            val name = file.name ?: continue
            onProgress(fileIndex + 1, files.size, "File: $name")
            if (outputFolder.findFile(name) != null) {
                onLog("[LEWATI] $name (sudah ada di hasil)")
                continue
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
            if (!isJsonDepthSafe(jsonText, 128)) {
                onLog("[!] Lewati $name: struktur JSON melebihi 128 tingkat atau tidak seimbang.")
                continue
            }
            val data = try {
                JsonParser.parseString(jsonText)
            } catch (e: Exception) {
                onLog("[!] Gagal parse $name: ${e.message}")
                continue
            }

            val targets = collector.collect(name, data, faceWidth, plainWidth, ::wrapText)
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
                if (stateFile != null) {
                    stateText?.toIntOrNull() ?: run {
                        onLog("[CHECKPOINT] $name: file .state ada tetapi tidak valid/tidak terbaca; mulai dari 0 agar tidak ada teks terlewati.")
                        0
                    }
                } else if (checkpointPrefs.contains(prefKey)) {
                    checkpointPrefs.getInt(prefKey, 0)
                } else {
                    try {
                        val originalText = storage.readText(file)
                        val originalData = originalText?.let { JsonParser.parseString(it) }
                        val originalTargets = originalData?.let {
                            collector.collect(name, it, faceWidth, plainWidth, ::wrapText)
                        }
                        if (originalTargets != null && originalTargets.size == targets.size) {
                            val recovered = originalTargets.zip(targets)
                                .takeWhile { (original, saved) -> original.teks != saved.teks }
                                .size
                            if (recovered > 0) {
                                onLog("[CHECKPOINT] $name: indeks lama dipulihkan secara aman dari isi JSON ($recovered/${targets.size}).")
                            } else {
                                onLog("[CHECKPOINT] $name: checkpoint lama tidak memiliki .state; posisi tidak dapat dipastikan, mulai dari 0 agar teks tidak terlewati.")
                            }
                            recovered
                        } else {
                            onLog("[CHECKPOINT] $name: struktur checkpoint lama tidak cocok dengan file asli; mulai dari 0.")
                            0
                        }
                    } catch (e: Exception) {
                        onLog("[CHECKPOINT] $name: gagal membaca checkpoint lama (${e.message}); mulai dari 0.")
                        0
                    }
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
                index = end

                writeJson(checkpointFolder, name, data)
                if (!storage.writeCheckpointIndex(checkpointFolder, "$name.state", index.toString())) {
                    throw IllegalStateException("Indeks checkpoint $name gagal disimpan ke temp_checkpoint pada teks $index. Checkpoint JSON dipertahankan; proses dihentikan agar posisi tidak hilang.")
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

    private fun writeJson(folder: DocumentFile, name: String, data: JsonElement) {
        storage.writeVerifiedReplace(folder, name, gson.toJson(data).toByteArray(Charsets.UTF_8))
    }

    private fun isJsonDepthSafe(raw: String, limit: Int): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in raw) {
            if (inString) {
                if (escaped) escaped = false
                else when (ch) {
                    '\\\\' -> escaped = true
                    '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> { depth++; if (depth > limit) return false }
                '}', ']' -> { depth--; if (depth < 0) return false }
            }
        }
        return !inString && depth == 0
    }

    private val codePattern = Regex(
        """(\\\\ [Tt]\\[[^\\]]*\\]|\\\\[a-zA-Z]+\\[\\d+\\]|\\\\[a-zA-Z]+|\\\\\\\\W|<[^>]+>|%+\\d+|\\{\\d+\\})""".replace(" ", "")
    )

    private fun wrapText(text: String, maxWidth: Int): String {
        val result = mutableListOf<String>()
        for (paragraph in text.split("\\n")) {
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
        return result.joinToString("\\n")
    }
}
