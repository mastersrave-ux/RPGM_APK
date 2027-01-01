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
        var activeAsli: String? = null
        current.lineSequence().forEach { line ->
            when {
                line.startsWith("### ") && "|" in line -> {
                    activeFilename = line.substringAfter("|").trim()
                    activeAsli = null
                }
                line.startsWith("ASLI:") -> {
                    activeAsli = line.removePrefix("ASLI:").trim()
                }
                line.startsWith("ARTI:") -> {
                    val entryFilename = activeFilename
                    val source = activeAsli
                    if (entryFilename != null && source != null) {
                        known.add(entryFilename to source)
                    }
                    activeAsli = null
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
