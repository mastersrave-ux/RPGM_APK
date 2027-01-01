package com.ujang.rpgmkotlin

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * Parser target RPG Maker yang tidak bergantung pada Activity.
 * Logika ekstraksi dipertahankan; pembungkus baris diinjeksi dari pemanggil.
 */
internal class RpgmTargetCollector {
    data class Target(val teks: String, val lebar: Int?, val apply: (String) -> Unit, val isHelp: Boolean = false)

    private val polaDialogScript = Regex(
        """^(\\s*${'        """(\\ [Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})""".replace(" ", "")
    )

private fun kumpulkanTargetEventList(list: JsonArray, targets: MutableList<Target>, lebarWajah: Int, lebarPolos: Int, bungkusBarisPintar: (String, Int) -> String) {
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
                            val barisFinal = baris.toMutableList()
                            while (barisFinal.size < grup.size) barisFinal.add("")
                            grup.forEachIndexed { idx, item ->
                                val p = item.getAsJsonArray("parameters") ?: JsonArray()
                                val newParams = JsonArray()
                                newParams.add(barisFinal[idx])
                                for (k in 1 until p.size()) newParams.add(p[k])
                                item.add("parameters", newParams)
                            }
                            val posisiAkhir = list.indexOf(grup.last()) + 1
                            val extraCommands = barisFinal.drop(grup.size).map { line ->
                                JsonObject().apply {
                                    addProperty("code", 401)
                                    addProperty("indent", grup.last().get("indent")?.asInt ?: 0)
                                    add("parameters", JsonArray().apply { add(line) })
                                }
                            }
                            if (extraCommands.isNotEmpty()) {
                                val rebuilt = JsonArray()
                                for (position in 0..list.size()) {
                                    if (position == posisiAkhir) extraCommands.forEach { rebuilt.add(it) }
                                    if (position < list.size()) rebuilt.add(list[position])
                                }
                                while (list.size() > 0) list.remove(list.size() - 1)
                                rebuilt.forEach { list.add(it) }
                            }
                        })
                    }
                    i = j
                    continue
                }
            }
            108 -> {
                if (params.size() > 0 && params[0].isJsonPrimitive && params[0].asString == "選択肢ヘルプ") {
                    var j = i + 1
                    while (j < list.size()) {
                        val help = list[j].asJsonObject
                        if (help.get("code")?.asInt != 408) break
                        val hp = help.getAsJsonArray("parameters")
                        if (hp != null && hp.size() > 0 && hp[0].isJsonPrimitive && hp[0].asString.isNotBlank()) {
                            val text = hp[0].asString
                            targets.add(Target(text, null, { result -> hp.set(0, com.google.gson.JsonPrimitive(result)) }, isHelp = true))
                        }
                        j++
                    }
                    i = j
                    continue
                }
            }
            355, 655 -> {
                if (params.size() > 0 && params[0].isJsonPrimitive && params[0].asString.isNotBlank()) {
                    val match = polaDialogScript.matchEntire(params[0].asString)
                    if (match != null) {
                        val source = Regex("""\\\\(.)""").replace(match.groupValues[3]) {
                            if (it.groupValues[1] == "n") "\\n" else it.groupValues[1]
                        }
                        if (source.isNotBlank()) {
                            val quote = match.groupValues[2]
                            val prefix = match.groupValues[1]
                            val suffix = match.groupValues[4]
                            targets.add(Target(source, null) { result ->
                                val safe = result.replace("\\\\", "\\\\\\\\")
                                    .replace(quote, "\\\\$quote")
                                    .replace("\\n", "\\\\n")
                                params[0] = com.google.gson.JsonPrimitive(prefix + safe + suffix)
                            })
                        }
                    }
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

fun collect(filename: String, data: JsonElement, lebarWajah: Int, lebarPolos: Int, bungkusBarisPintar: (String, Int) -> String): List<Target> {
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
                                kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar)
                            }
                        }
                    }
                }
            }
        }
        filename == "CommonEvents.json" && data.isJsonArray -> {
            data.asJsonArray.forEach { ev ->
                if (ev.isJsonObject) ev.asJsonObject.getAsJsonArray("list")?.let { kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar) }
            }
        }
        filename == "scenario.json" && data.isJsonObject -> {
            data.asJsonObject.entrySet().forEach { entry ->
                if (entry.value.isJsonArray) kumpulkanTargetEventList(entry.value.asJsonArray, targets, lebarWajah, lebarPolos, bungkusBarisPintar)
            }
        }
        filename == "Troops.json" && data.isJsonArray -> {
            data.asJsonArray.forEach { troop ->
                if (troop.isJsonObject) troop.asJsonObject.getAsJsonArray("pages")?.forEach { page ->
                    if (page.isJsonObject) page.asJsonObject.getAsJsonArray("list")?.let { kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar) }
                }
            }
        }
        filename == "System.json" && data.isJsonObject -> {
            val system = data.asJsonObject
            val terms = system.getAsJsonObject("terms")
            val arrays = mutableListOf<JsonArray>()
            listOf("basic", "commands", "params").forEach { key -> terms?.getAsJsonArray(key)?.let { arrays.add(it) } }
            listOf("elements", "skillTypes", "weaponTypes", "armorTypes", "equipTypes").forEach { key -> system.getAsJsonArray(key)?.let { arrays.add(it) } }
            arrays.forEach { array ->
                for (idx in 0 until array.size()) if (array[idx].isJsonPrimitive && array[idx].asString.isNotBlank()) {
                    val text = array[idx].asString
                    targets.add(Target(text, null) { result -> array.set(idx, com.google.gson.JsonPrimitive(result)) })
                }
            }
            terms?.getAsJsonObject("messages")?.entrySet()?.forEach { entry ->
                if (entry.value.isJsonPrimitive && entry.value.asString.isNotBlank()) {
                    val text = entry.value.asString
                    targets.add(Target(text, null) { result -> terms.getAsJsonObject("messages").addProperty(entry.key, result) })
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
    if (filename == "scenario.json") targets.removeAll { it.teks.trimStart().startsWith("//") }

    return targets.filter {
        polaKodeRpgm.replace(it.teks, "").isNotBlank()
    }
}


}
}gameVariables\\.setValue\\(\\s*21\\s*,\\s*([\"'])(?!(?:[A-Za-z]{3,10}[\\^>]?\\.)?/)(?:[A-Z][a-z]*[A-Z][A-Za-z]*[\\^>]?\\.)?)((?:\\\\.|(?!\\2)[^\\\\])+)(\\2\\s*\\)\\s*;?\\s*)${'        """(\\ [Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})""".replace(" ", "")
    )

private fun kumpulkanTargetEventList(list: JsonArray, targets: MutableList<Target>, lebarWajah: Int, lebarPolos: Int, bungkusBarisPintar: (String, Int) -> String) {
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
                            val barisFinal = baris.toMutableList()
                            while (barisFinal.size < grup.size) barisFinal.add("")
                            grup.forEachIndexed { idx, item ->
                                val p = item.getAsJsonArray("parameters") ?: JsonArray()
                                val newParams = JsonArray()
                                newParams.add(barisFinal[idx])
                                for (k in 1 until p.size()) newParams.add(p[k])
                                item.add("parameters", newParams)
                            }
                            val posisiAkhir = list.indexOf(grup.last()) + 1
                            val extraCommands = barisFinal.drop(grup.size).map { line ->
                                JsonObject().apply {
                                    addProperty("code", 401)
                                    addProperty("indent", grup.last().get("indent")?.asInt ?: 0)
                                    add("parameters", JsonArray().apply { add(line) })
                                }
                            }
                            if (extraCommands.isNotEmpty()) {
                                val rebuilt = JsonArray()
                                for (position in 0..list.size()) {
                                    if (position == posisiAkhir) extraCommands.forEach { rebuilt.add(it) }
                                    if (position < list.size()) rebuilt.add(list[position])
                                }
                                while (list.size() > 0) list.remove(list.size() - 1)
                                rebuilt.forEach { list.add(it) }
                            }
                        })
                    }
                    i = j
                    continue
                }
            }
            108 -> {
                if (params.size() > 0 && params[0].isJsonPrimitive && params[0].asString == "選択肢ヘルプ") {
                    var j = i + 1
                    while (j < list.size()) {
                        val help = list[j].asJsonObject
                        if (help.get("code")?.asInt != 408) break
                        val hp = help.getAsJsonArray("parameters")
                        if (hp != null && hp.size() > 0 && hp[0].isJsonPrimitive && hp[0].asString.isNotBlank()) {
                            val text = hp[0].asString
                            targets.add(Target(text, null) { result -> hp.set(0, com.google.gson.JsonPrimitive(result)) })
                        }
                        j++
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

fun collect(filename: String, data: JsonElement, lebarWajah: Int, lebarPolos: Int, bungkusBarisPintar: (String, Int) -> String): List<Target> {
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
                                kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar)
                            }
                        }
                    }
                }
            }
        }
        filename == "CommonEvents.json" && data.isJsonArray -> {
            data.asJsonArray.forEach { ev ->
                if (ev.isJsonObject) ev.asJsonObject.getAsJsonArray("list")?.let { kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar) }
            }
        }
        filename == "scenario.json" && data.isJsonObject -> {
            data.asJsonObject.entrySet().forEach { entry ->
                if (entry.value.isJsonArray) kumpulkanTargetEventList(entry.value.asJsonArray, targets, lebarWajah, lebarPolos, bungkusBarisPintar)
            }
        }
        filename == "Troops.json" && data.isJsonArray -> {
            data.asJsonArray.forEach { troop ->
                if (troop.isJsonObject) troop.asJsonObject.getAsJsonArray("pages")?.forEach { page ->
                    if (page.isJsonObject) page.asJsonObject.getAsJsonArray("list")?.let { kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar) }
                }
            }
        }
        filename == "System.json" && data.isJsonObject -> {
            val system = data.asJsonObject
            val terms = system.getAsJsonObject("terms")
            val arrays = mutableListOf<JsonArray>()
            listOf("basic", "commands", "params").forEach { key -> terms?.getAsJsonArray(key)?.let { arrays.add(it) } }
            listOf("elements", "skillTypes", "weaponTypes", "armorTypes", "equipTypes").forEach { key -> system.getAsJsonArray(key)?.let { arrays.add(it) } }
            arrays.forEach { array ->
                for (idx in 0 until array.size()) if (array[idx].isJsonPrimitive && array[idx].asString.isNotBlank()) {
                    val text = array[idx].asString
                    targets.add(Target(text, null) { result -> array.set(idx, com.google.gson.JsonPrimitive(result)) })
                }
            }
            terms?.getAsJsonObject("messages")?.entrySet()?.forEach { entry ->
                if (entry.value.isJsonPrimitive && entry.value.asString.isNotBlank()) {
                    val text = entry.value.asString
                    targets.add(Target(text, null) { result -> terms.getAsJsonObject("messages").addProperty(entry.key, result) })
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
        polaKodeRpgm.replace(it.teks, "").isNotBlank()
    }
}


}
}"""
    )

    private val polaKodeRpgm = Regex(
        """(\\ [Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})""".replace(" ", "")
    )

private fun kumpulkanTargetEventList(list: JsonArray, targets: MutableList<Target>, lebarWajah: Int, lebarPolos: Int, bungkusBarisPintar: (String, Int) -> String) {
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
                            val barisFinal = baris.toMutableList()
                            while (barisFinal.size < grup.size) barisFinal.add("")
                            grup.forEachIndexed { idx, item ->
                                val p = item.getAsJsonArray("parameters") ?: JsonArray()
                                val newParams = JsonArray()
                                newParams.add(barisFinal[idx])
                                for (k in 1 until p.size()) newParams.add(p[k])
                                item.add("parameters", newParams)
                            }
                            val posisiAkhir = list.indexOf(grup.last()) + 1
                            val extraCommands = barisFinal.drop(grup.size).map { line ->
                                JsonObject().apply {
                                    addProperty("code", 401)
                                    addProperty("indent", grup.last().get("indent")?.asInt ?: 0)
                                    add("parameters", JsonArray().apply { add(line) })
                                }
                            }
                            if (extraCommands.isNotEmpty()) {
                                val rebuilt = JsonArray()
                                for (position in 0..list.size()) {
                                    if (position == posisiAkhir) extraCommands.forEach { rebuilt.add(it) }
                                    if (position < list.size()) rebuilt.add(list[position])
                                }
                                while (list.size() > 0) list.remove(list.size() - 1)
                                rebuilt.forEach { list.add(it) }
                            }
                        })
                    }
                    i = j
                    continue
                }
            }
            108 -> {
                if (params.size() > 0 && params[0].isJsonPrimitive && params[0].asString == "選択肢ヘルプ") {
                    var j = i + 1
                    while (j < list.size()) {
                        val help = list[j].asJsonObject
                        if (help.get("code")?.asInt != 408) break
                        val hp = help.getAsJsonArray("parameters")
                        if (hp != null && hp.size() > 0 && hp[0].isJsonPrimitive && hp[0].asString.isNotBlank()) {
                            val text = hp[0].asString
                            targets.add(Target(text, null) { result -> hp.set(0, com.google.gson.JsonPrimitive(result)) })
                        }
                        j++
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

fun collect(filename: String, data: JsonElement, lebarWajah: Int, lebarPolos: Int, bungkusBarisPintar: (String, Int) -> String): List<Target> {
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
                                kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar)
                            }
                        }
                    }
                }
            }
        }
        filename == "CommonEvents.json" && data.isJsonArray -> {
            data.asJsonArray.forEach { ev ->
                if (ev.isJsonObject) ev.asJsonObject.getAsJsonArray("list")?.let { kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar) }
            }
        }
        filename == "scenario.json" && data.isJsonObject -> {
            data.asJsonObject.entrySet().forEach { entry ->
                if (entry.value.isJsonArray) kumpulkanTargetEventList(entry.value.asJsonArray, targets, lebarWajah, lebarPolos, bungkusBarisPintar)
            }
        }
        filename == "Troops.json" && data.isJsonArray -> {
            data.asJsonArray.forEach { troop ->
                if (troop.isJsonObject) troop.asJsonObject.getAsJsonArray("pages")?.forEach { page ->
                    if (page.isJsonObject) page.asJsonObject.getAsJsonArray("list")?.let { kumpulkanTargetEventList(it, targets, lebarWajah, lebarPolos, bungkusBarisPintar) }
                }
            }
        }
        filename == "System.json" && data.isJsonObject -> {
            val system = data.asJsonObject
            val terms = system.getAsJsonObject("terms")
            val arrays = mutableListOf<JsonArray>()
            listOf("basic", "commands", "params").forEach { key -> terms?.getAsJsonArray(key)?.let { arrays.add(it) } }
            listOf("elements", "skillTypes", "weaponTypes", "armorTypes", "equipTypes").forEach { key -> system.getAsJsonArray(key)?.let { arrays.add(it) } }
            arrays.forEach { array ->
                for (idx in 0 until array.size()) if (array[idx].isJsonPrimitive && array[idx].asString.isNotBlank()) {
                    val text = array[idx].asString
                    targets.add(Target(text, null) { result -> array.set(idx, com.google.gson.JsonPrimitive(result)) })
                }
            }
            terms?.getAsJsonObject("messages")?.entrySet()?.forEach { entry ->
                if (entry.value.isJsonPrimitive && entry.value.asString.isNotBlank()) {
                    val text = entry.value.asString
                    targets.add(Target(text, null) { result -> terms.getAsJsonObject("messages").addProperty(entry.key, result) })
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
        polaKodeRpgm.replace(it.teks, "").isNotBlank()
    }
}


}
