package com.ujang.rpgmkotlin

/**
 * Persists failed translation entries independently from Activity/UI state.
 *
 * Identity is (filename, trimmed source text), so identical strings in
 * different RPG Maker JSON files remain separate manual entries.
 */
internal class ManualFailureStore(
    private val storage: ProjectStorage,
    private val log: (String) -> Unit = {}
) {
    fun append(filename: String, texts: List<String>): Boolean {
        val current = if (storage.findFile("manual.txt") != null) {
            storage.readTextFile("manual.txt") ?: run {
                log("[MANUAL ERROR] manual.txt sudah ada tetapi tidak dapat dibaca; file tidak akan ditimpa.")
                return false
            }
        } else ""

        val known = mutableSetOf<Pair<String, String>>()
        var activeFilename: String? = null
        var activeAsliLines: MutableList<String>? = null
        current.lineSequence().forEach { line ->
            when {
                line.startsWith("### ") && "|" in line -> {
                    activeFilename = line.substringAfter("|").trim()
                    activeAsliLines = null
                }
                line.startsWith("ASLI:") -> {
                    activeAsliLines = mutableListOf(line.removePrefix("ASLI:").trimEnd())
                }
                line.startsWith("ARTI:") -> {
                    val entryFilename = activeFilename
                    val source = activeAsliLines?.joinToString("\n")?.trim()
                    if (entryFilename != null && !source.isNullOrBlank()) {
                        known.add(entryFilename to source)
                    }
                    activeAsliLines = null
                }
                activeAsliLines != null -> {
                    // ASLI dapat berisi beberapa baris; kumpulkan sampai penanda ARTI.
                    activeAsliLines!!.add(line)
                }
            }
        }

        val pending = texts.distinct().filter { it.isNotBlank() && (filename to it.trim()) !in known }
        if (pending.isEmpty()) return true

        val startNumber = current.lineSequence().count { it.startsWith("### ") } + 1
        val extra = pending.mapIndexed { index, text ->
            "### ${startNumber + index} | $filename\nASLI: $text\nARTI: "
        }.joinToString("\n\n")
        val updated = current.trimEnd() + if (current.isBlank()) extra else "\n\n$extra"

        return try {
            val root = storage.root() ?: return false
            storage.writeVerifiedReplace(root, "manual.txt", updated.toByteArray(Charsets.UTF_8))
            log("[MANUAL] ${pending.size} teks gagal berhasil ditambahkan dan diverifikasi di manual.txt")
            true
        } catch (e: Exception) {
            log("[MANUAL ERROR] Gagal menyimpan teks ke manual.txt: ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }
}
