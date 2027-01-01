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
            listOf("2", "First line\\nSecond line"),
            listOf("3", "plain")
        )
        assertEquals(rows, CsvCodec.parse(CsvCodec.encode(rows)))
    }

    @Test fun csvAcceptsCrLfAndEscapedQuotes() {
        assertEquals(
            listOf(listOf("id", "en"), listOf("1", "He said \"yes\"")),
            CsvCodec.parse("id,en\\r\\n1,\"He said \"\"yes\"\"\"\\r\\n")
        )
    }

    @Test fun csvRejectsUnclosedQuotedField() {
        assertThrows(IllegalArgumentException::class.java) {
            CsvCodec.parse("id,en\\r\\n1,\"unfinished")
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
