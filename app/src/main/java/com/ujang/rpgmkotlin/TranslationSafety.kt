package com.ujang.rpgmkotlin

/** Pure parsers/validators used by translation workers and JVM unit tests. */
internal object CsvCodec {
    fun parse(text: String): List<List<String>> {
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

    fun encode(rows: List<List<String>>): String = rows.joinToString("\r\n") { row ->
        row.joinToString(",") { value ->
            if (value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')) {
                "\"" + value.replace("\"", "\"\"") + "\""
            } else value
        }
    } + "\r\n"
}

internal object JsonDepthValidator {
    fun isSafe(raw: String, limit: Int): Boolean {
        require(limit > 0) { "Batas kedalaman JSON harus lebih besar dari nol." }
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in raw) {
            if (inString) {
                if (escaped) escaped = false
                else when (ch) {
                    '\\' -> escaped = true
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
}

/**
 * Keeps plugin string indices identical between extraction and import.
 * Every quoted literal on a non-comment line consumes an index, including
 * literals that are intentionally excluded from translation.
 */
internal object PluginJsTranslationCodec {
    private val literal = Regex("""(["'])(.*?)(?<!\\)\1""")

    fun parseSelected(report: String): Map<String, String> = report.lineSequence()
        .mapNotNull { line ->
            val parts = line.split(" ||| ", limit = 2)
            if (parts.size == 2 && Regex("^TX_\\d+$").matches(parts[0])) {
                parts[0] to parts[1]
            } else null
        }
        .toMap()

    fun availableKeys(source: String): Set<String> {
        val keys = mutableSetOf<String>()
        var index = 0
        source.split("\n").forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
                return@forEach
            }
            literal.findAll(line).forEach {
                keys.add("TX_" + index.toString().padStart(4, '0'))
                index++
            }
        }
        return keys
    }

    fun apply(source: String, translations: Map<String, String>): String {
        var index = 0
        return source.split("\n").joinToString("\n") { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
                line
            } else {
                literal.replace(line) { match ->
                    val key = "TX_" + index.toString().padStart(4, '0')
                    index++
                    val translated = translations[key]
                    if (translated == null) match.value
                    else {
                        val quote = match.groupValues[1]
                        quote + translated.replace("\\", "\\\\").replace(quote, "\\$quote") + quote
                    }
                }
            }
        }
    }
}

/** Validates that a saved resume index belongs to the exact checkpoint contents. */
internal object CheckpointStateCodec {
    fun encode(index: Int, checkpointText: String): String {
        require(index >= 0) { "Checkpoint index cannot be negative." }
        return "$index|${sha256(checkpointText)}"
    }

    fun decode(stateText: String?, checkpointText: String, maxIndex: Int): Int? {
        if (stateText == null || maxIndex < 0) return null
        val parts = stateText.trim().split("|")
        if (parts.size != 2) return null
        val index = parts[0].toIntOrNull() ?: return null
        if (index !in 0..maxIndex) return null
        val savedHash = parts[1]
        if (!Regex("[0-9a-fA-F]{64}").matches(savedHash)) return null
        return index.takeIf { savedHash.equals(sha256(checkpointText), ignoreCase = true) }
    }

    private fun sha256(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}


internal object ManualReportChecker {
    data class Entry(val filename: String, val source: String, val translation: String)
    private val rpgmCode = Regex(
        """(\\[Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})"""
    )
    private val leftoverXml = Regex("""<\s*[xk]\s+id\s*=\s*["']?\d+["']?\s*/?\s*>""", RegexOption.IGNORE_CASE)
    private val untranslatedScript = Regex("[A-Za-z\\u3040-\\u30ff\\u3400-\\u9fff]")

    fun parse(manual: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        var filename: String? = null
        var sourceLines: MutableList<String>? = null
        var translationLines: MutableList<String>? = null
        fun finish() {
            val file = filename
            val source = sourceLines?.joinToString("\n")?.trim().orEmpty()
            val translation = translationLines?.joinToString("\n")?.trim().orEmpty()
            if (file != null && source.isNotBlank()) entries.add(Entry(file, source, translation))
            sourceLines = null
            translationLines = null
        }
        manual.removePrefix("\uFEFF").lineSequence().forEach { line ->
            when {
                line.startsWith("### ") && "|" in line -> {
                    finish()
                    filename = line.substringAfter("|").trim()
                }
                line.startsWith("ASLI:") && translationLines == null ->
                    sourceLines = mutableListOf(line.removePrefix("ASLI:").trimStart())
                line.startsWith("ARTI:") && sourceLines != null ->
                    translationLines = mutableListOf(line.removePrefix("ARTI:").trimStart())
                sourceLines != null && translationLines == null -> sourceLines!!.add(line)
                translationLines != null -> translationLines!!.add(line)
            }
        }
        finish()
        return entries
    }

    fun createReport(manual: String, dictionaryKeys: Set<String> = emptySet(), characterNames: Set<String> = emptySet()): String {
        val issues = mutableListOf<String>()
        val dictionary = dictionaryKeys.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val names = characterNames.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        parse(manual).forEachIndexed { index, entry ->
            val source = entry.source.trim()
            val translated = entry.translation.trim()
            val problems = mutableListOf<String>()
            if (translated.isEmpty()) {
                problems.add("Kolom ARTI masih kosong")
            } else {
                val expectedCodes = rpgmCode.findAll(source).map { it.value }.toList()
                val actualCodes = rpgmCode.findAll(translated).map { it.value }.toList()
                if (expectedCodes.sorted() != actualCodes.sorted()) problems.add("Kode RPG Maker berubah/hilang")
                if (leftoverXml.containsMatchIn(translated)) problems.add("Ada token XML yang tidak pulih")
                if (translated.contains("BATAS_BARIS", ignoreCase = true)) problems.add("Pemisah batch bocor ke hasil")
                if (source == translated && source.lowercase() !in dictionary && source !in names) {
                    val plain = rpgmCode.replace(source, "")
                    if (untranslatedScript.containsMatchIn(plain)) problems.add("Tidak berubah (sama persis dengan ASLI)")
                }
            }
            if (problems.isNotEmpty()) {
                issues.add(
                    "### " + (index + 1) + " | " + entry.filename + "\n" +
                        "MASALAH : " + problems.joinToString("; ") + "\n" +
                        "ASLI    : " + entry.source + "\n" +
                        "ARTI    : " + entry.translation + "\n"
                )
            }
        }
        return if (issues.isEmpty()) {
            "LAPORAN PENGECEKAN manual.txt (0 baris perlu dicek)\n\nTidak ada masalah.\n"
        } else {
            "LAPORAN PENGECEKAN manual.txt (" + issues.size + " baris perlu dicek)\n" + "=".repeat(55) + "\n\n" + issues.joinToString("\n")
        }
    }
}


/**
 * Parses the existing manual failure ledger without merging identical source
 * strings that belong to different RPG Maker files.
 */
internal object ManualFailureCodec {
    fun appendText(current: String, extra: String): String {
        if (current.isEmpty()) return extra
        val separator = when {
            current.endsWith("\n\n") -> ""
            current.endsWith("\n") -> "\n"
            else -> "\n\n"
        }
        return current + separator + extra
    }

    fun knownEntries(current: String): Set<Pair<String, String>> {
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
                    val source = activeAsliLines?.joinToString("\n")?.trim()
                    if (activeFilename != null && !source.isNullOrBlank()) {
                        known.add(activeFilename!! to source)
                    }
                    activeAsliLines = null
                }
                activeAsliLines != null -> activeAsliLines!!.add(line)
            }
        }
        return known
    }
}
