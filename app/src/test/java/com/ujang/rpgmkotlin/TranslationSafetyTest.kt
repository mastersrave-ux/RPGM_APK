package com.ujang.rpgmkotlin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationSafetyTest {
    @Test fun csvRoundTripsQuotedCommaQuotesAndMultilineFields() {
        val rows = listOf(
            listOf("id", "en"),
            listOf("1", "Hello, \"world\""),
            listOf("2", "First line\nSecond line"),
            listOf("3", "plain")
        )
        assertEquals(rows, CsvCodec.parse(CsvCodec.encode(rows)))
    }

    @Test fun csvAcceptsCrLfAndEscapedQuotes() {
        assertEquals(
            listOf(listOf("id", "en"), listOf("1", "He said \"yes\"")),
            CsvCodec.parse("id,en\r\n1,\"He said \"\"yes\"\"\"\r\n")
        )
    }

    @Test fun csvRejectsUnclosedQuotedField() {
        assertThrows(IllegalArgumentException::class.java) {
            CsvCodec.parse("id,en\r\n1,\"unfinished")
        }
    }

    @Test fun jsonDepthValidatorIgnoresBracketsInsideStrings() {
        assertTrue(JsonDepthValidator.isSafe("""{"text":"[[[ not nesting ]]]","items":[1,2]}""", 2))
    }

    @Test fun jsonDepthValidatorRejectsTooDeepOrUnbalancedInput() {
        assertFalse(JsonDepthValidator.isSafe("""{"a":{"b":{"c":1}}}""", 2))
        assertFalse(JsonDepthValidator.isSafe("""{"a":[1,2]""", 10))
        assertFalse(JsonDepthValidator.isSafe("""{"a":1}}""", 10))
    }

    @Test fun jsonDepthValidatorRejectsUnterminatedString() {
        assertFalse(JsonDepthValidator.isSafe("""{"a":"unfinished}""", 10))
    }
}

class PluginJsTranslationCodecTest {
    @Test fun uncheckedAndSkipEntriesAreNotImported() {
        val report = "TX_0000 ||| Are you sure?\nSKIP_TX_0001 ||| OpenMenu\nTX_0002 ||| Welcome!"
        assertEquals(
            mapOf("TX_0000" to "Are you sure?", "TX_0002" to "Welcome!"),
            PluginJsTranslationCodec.parseSelected(report)
        )
    }

    @Test fun importKeepsIndicesWhenEarlierStringsAreNotSelected() {
        val source = """const command = "OpenMenu"; const message = "Are you sure?";"""
        val translated = PluginJsTranslationCodec.apply(
            source,
            mapOf("TX_0001" to "Apakah kamu yakin?")
        )
        assertEquals(
            """const command = "OpenMenu"; const message = "Apakah kamu yakin?";""",
            translated
        )
    }

    @Test fun duplicateTextInDifferentLiteralsKeepsSeparateIndices() {
        val source = """const first = "Hello"; const second = "Hello";"""
        val translated = PluginJsTranslationCodec.apply(
            source,
            mapOf("TX_0000" to "Halo", "TX_0001" to "Hai")
        )
        assertEquals("""const first = "Halo"; const second = "Hai";""", translated)
    }

    @Test fun commentsDoNotConsumeIndicesAndUnselectedLiteralsStayExact() {
        val source = """// "comment string"
const key = "hp_gauge";
const text = 'Open the door';"""
        val translated = PluginJsTranslationCodec.apply(
            source,
            mapOf("TX_0001" to "Buka pintu")
        )
        assertEquals(
            """// "comment string"
const key = "hp_gauge";
const text = 'Buka pintu';""",
            translated
        )
    }

    @Test fun translationEscapesQuoteAndBackslashForOriginalQuoteStyle() {
        val source = """const text = "Hello"; const other = 'Hi';"""
        val translated = PluginJsTranslationCodec.apply(
            source,
            mapOf("TX_0000" to """Dia berkata "ya" \\ aman""", "TX_0001" to "It's fine")
        )
        assertEquals(
            """const text = "Dia berkata \"ya\" \\\\ aman"; const other = 'It\'s fine';""",
            translated
        )
    }

    @Test fun availableKeysIncludeNonCandidateStringLiterals() {
        val source = """const command = "OpenMenu"; const text = "Are you sure?";"""
        assertEquals(setOf("TX_0000", "TX_0001"), PluginJsTranslationCodec.availableKeys(source))
    }
}


class CheckpointStateCodecTest {
    @Test fun checkpointIndexIsAcceptedOnlyForMatchingContent() {
        val json = """{"items":[1,2]}"""
        val state = CheckpointStateCodec.encode(2, json)
        assertEquals(2, CheckpointStateCodec.decode(state, json, 2))
        assertEquals(null, CheckpointStateCodec.decode(state, """{"items":[1,2,3]}""", 3))
    }

    @Test fun checkpointRejectsMalformedOrOutOfRangeState() {
        val json = """{"items":[]}"""
        assertEquals(null, CheckpointStateCodec.decode(null, json, 4))
        assertEquals(null, CheckpointStateCodec.decode("bad", json, 4))
        assertEquals(null, CheckpointStateCodec.decode("5|" + "a".repeat(64), json, 4))
        assertEquals(null, CheckpointStateCodec.decode("-1|" + "a".repeat(64), json, 4))
        assertEquals(null, CheckpointStateCodec.decode("1|not-a-hash", json, 4))
    }

    @Test fun checkpointAcceptsLastValidIndex() {
        val json = """{"done":true}"""
        assertEquals(4, CheckpointStateCodec.decode(CheckpointStateCodec.encode(4, json), json, 4))
    }
}

class ManualFailureCodecTest {
    @Test fun appendingPreservesExistingTrailingWhitespaceExactly() {
        val current = "Existing manual entry\nARTI:   \n  "
        val extra = "### 2 | Map002.json\nASLI: New text\nARTI: "
        assertEquals(current + "\n\n" + extra, ManualFailureCodec.appendText(current, extra))
    }

    @Test fun appendingUsesOnlyOneBlankSeparatorWhenAlreadyPresent() {
        val current = "Existing entry\n\n"
        val extra = "### 2 | Map002.json\nASLI: New text\nARTI: "
        assertEquals(current + extra, ManualFailureCodec.appendText(current, extra))
    }

    @Test fun appendingToEmptyReportReturnsEntryWithoutPrefix() {
        val extra = "### 1 | Map002.json\nASLI: New text\nARTI: "
        assertEquals(extra, ManualFailureCodec.appendText("", extra))
    }

    @Test fun identicalTextInDifferentFilesRemainsSeparate() {
        val report = """### 1 | Map001.json
ASLI: Hello
ARTI: Halo

### 2 | CommonEvents.json
ASLI: Hello
ARTI: Hai"""
        assertEquals(
            setOf("Map001.json" to "Hello", "CommonEvents.json" to "Hello"),
            ManualFailureCodec.knownEntries(report)
        )
    }

    @Test fun multilineSourceTextIsKeptAsOneEntry() {
        val report = """### 1 | Map002.json
ASLI: First line
Second line
ARTI: """
        assertEquals(
            setOf("Map002.json" to "First line\nSecond line"),
            ManualFailureCodec.knownEntries(report)
        )
    }
}


class ManualReportCheckerTest {
    @Test fun reportsEmptyTranslationAndChangedRpgmCode() {
        val manual = """### 1 | Map001.json
ASLI: Hello \C[2]world
ARTI:

### 2 | Map001.json
ASLI: Hello \C[2]world
ARTI: Halo world"""
        val report = ManualReportChecker.createReport(manual)
        assertTrue(report.contains("Kolom ARTI masih kosong"))
        assertTrue(report.contains("Kode RPG Maker berubah/hilang"))
    }

    @Test fun reportsXmlTokenAndBatchMarkerLeak() {
        val manual = """### 1 | Map001.json
ASLI: Hello
ARTI: <x id="1"/> Halo

### 2 | Map001.json
ASLI: Welcome
ARTI: BATAS_BARIS Selamat datang"""
        val report = ManualReportChecker.createReport(manual)
        assertTrue(report.contains("Ada token XML yang tidak pulih"))
        assertTrue(report.contains("Pemisah batch bocor ke hasil"))
    }

    @Test fun unchangedDictionaryAndCharacterNamesAreNotFlagged() {
        val manual = """### 1 | Map001.json
ASLI: Potion
ARTI: Potion

### 2 | Map001.json
ASLI: Harold
ARTI: Harold"""
        val report = ManualReportChecker.createReport(
            manual,
            dictionaryKeys = setOf("Potion"),
            characterNames = setOf("Harold")
        )
        assertTrue(report.contains("Tidak ada masalah."))
    }

    @Test fun unchangedEnglishSentenceIsFlagged() {
        val manual = """### 1 | Map001.json
ASLI: Are you sure?
ARTI: Are you sure?"""
        assertTrue(ManualReportChecker.createReport(manual).contains("Tidak berubah (sama persis dengan ASLI)"))
    }


    @Test fun rpgmCodeComparisonIgnoresTokenOrderLikePythonBaseline() {
        val manual = """### 1 | Map001.json
ASLI: \\C[2]Hello \\N[1]
ARTI: \\N[1]Halo \\C[2]"""
        assertFalse(ManualReportChecker.createReport(manual).contains("Kode RPG Maker berubah/hilang"))
    }

    @Test fun unrelatedXmlTagsAreNotMistakenForLeftoverProtectedTokens() {
        val manual = """### 1 | Map001.json
ASLI: Welcome
ARTI: <b>Selamat datang</b>"""
        assertFalse(ManualReportChecker.createReport(manual).contains("Ada token XML yang tidak pulih"))
    }

    @Test fun reportUsesPythonCommaSeparatorForMultipleProblems() {
        val manual = "### 1 | Map001.json\nASLI: Hello \\C[2]\nARTI: <x id=\"1\"/> BATAS_BARIS"
        val report = ManualReportChecker.createReport(manual)
        assertTrue(report.contains("MASALAH : Kode RPG Maker berubah/hilang, Ada token XML yang tidak pulih, Pemisah batch bocor ke hasil"))
    }

    @Test fun cleanReportMatchesPythonOutputExactly() {
        val manual = "### 1 | Map001.json\nASLI: Potion\nARTI: Potion"
        assertEquals("Tidak ada masalah.\n", ManualReportChecker.createReport(manual, dictionaryKeys = setOf("Potion")))
    }

    @Test fun parserKeepsMultilineSourceAsOneEntry() {
        val manual = """### 1 | Map001.json
ASLI: First line
Second line
ARTI: Baris pertama
Baris kedua"""
        val entries = ManualReportChecker.parse(manual)
        assertEquals(1, entries.size)
        assertEquals("First line\nSecond line", entries.single().source)
        assertEquals("Baris pertama\nBaris kedua", entries.single().translation)
    }

    @Test fun preservesEveryRpgMakerTokenFamilyFromPythonBaseline() {
        val tokens = """\\T[1] \\V[2] \\N[3] \\C[4] \\! <br> %1 {2}"""
        val manual = """### 1 | Map001.json
ASLI: $tokens
ARTI: $tokens"""
        assertFalse(ManualReportChecker.createReport(manual).contains("Kode RPG Maker berubah/hilang"))
    }

    @Test fun leftoverProtectedTokenDetectionIsCaseInsensitiveLikePython() {
        val manual = """### 1 | Map001.json
ASLI: Welcome
ARTI: <X ID=2/> Selamat datang"""
        assertTrue(ManualReportChecker.createReport(manual).contains("Ada token XML yang tidak pulih"))
    }

    @Test fun unchangedDictionaryEntryIsExemptRegardlessOfKeyCase() {
        val manual = """### 1 | Map001.json
ASLI: POTION
ARTI: POTION"""
        assertEquals(
            "Tidak ada masalah.\\n",
            ManualReportChecker.createReport(manual, dictionaryKeys = setOf("Potion"))
        )
    }
}
