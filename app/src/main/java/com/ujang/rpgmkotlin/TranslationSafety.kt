package com.ujang.rpgmkotlin

/**
 * Pure parsers/validators used by translation workers and JVM unit tests.
 */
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
                (ch == '\\n' || ch == '\\r') && !quoted -> {
                    if (ch == '\\r' && i + 1 < text.length && text[i + 1] == '\\n') i++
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

    fun encode(rows: List<List<String>>): String = rows.joinToString("\\r\\n") { row ->
        row.joinToString(",") { value ->
            if (value.contains(',') || value.contains('"') || value.contains('\\n') || value.contains('\\r')) {
                "\\\"" + value.replace("\\"", "\\"\\\"") + "\\""
            } else value
        }
    } + "\\r\\n"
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
}
