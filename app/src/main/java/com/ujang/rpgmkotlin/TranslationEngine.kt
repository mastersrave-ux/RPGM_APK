package com.ujang.rpgmkotlin

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * Lapisan mesin penerjemahan. Tidak membuat atau mengakses komponen UI.
 * State kamus/konteks/key dibagikan dari pemilik proyek agar perilaku lama tetap sama.
 */
internal class TranslationEngine(
    private val modelsProvider: () -> List<String>,
    private val DELAY_MS: Long,
    private val GAYA: String,
    private val apiKeys: MutableList<String>,
    private val kamus: MutableMap<String, String>,
    private val namaKarakter: MutableSet<String>,
    private val konteks: MutableList<String>,
    private val client: OkHttpClient,
    private val gson: Gson,
    private val amankanKode: (String) -> Pair<String, List<String>>,
    private val pulihkanKode: (String, List<String>) -> String,
    private val kodeLengkap: (String, List<String>) -> Boolean,
    private val rapikanHasil: (String, String, Int?) -> String,
    private val log: (String) -> Unit
) {
    private var modelIndex = 0
    private var keyIndex = 0

    suspend fun panggilGemini(prompt: String, modeJson: Boolean = false): String? {
        if (apiKeys.isEmpty()) {
            log("[!] Tidak ada API key")
            return null
        }

        return withContext(Dispatchers.IO) {
            var transientRetries = 0
            var keyAttempts = 0
            val models = modelsProvider().map { it.trim().removePrefix("models/") }.filter { it.isNotBlank() }.distinct()
            if (models.isEmpty()) return@withContext null
            modelIndex = modelIndex.coerceIn(0, models.lastIndex)
            val maxKeyAttempts = apiKeys.size * models.size

            while (keyAttempts < maxKeyAttempts) {
                currentCoroutineContext().ensureActive()
                val model = models[modelIndex]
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
                } else if (modelIndex + 1 < models.size) {
                    modelIndex++
                    keyIndex = 0
                    log("[MODEL] Beralih ke ${modelsProvider[modelIndex]}")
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

suspend fun translateSingle(text: String, lebarMaks: Int?, failedTexts: MutableList<String>? = null): String {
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

suspend fun translateBatch(items: List<Pair<String, Int?>>, failedTexts: MutableList<String>? = null): List<String> {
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
            // Teruskan failedTexts agar teks yang gagal pada fallback tetap masuk
            // ke manual.txt, bukan hilang dari pencatatan kegagalan.
            items.map { translateSingle(it.first, it.second, failedTexts) }
        }
    }
}
