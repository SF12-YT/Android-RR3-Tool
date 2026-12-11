package com.sf12.rr3tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Rr3LocalizationTest {
    @Test
    fun resolvesParallelGameTextAndEnglishLines() {
        val lookup = Rr3Localization.buildEnglishLookup(
            listOf("SERIES_TITLE_SPIRIT_OF_FERRARI", "STREAM_PURE_STOCK_CHALLENGE_TITLE"),
            listOf("Spirit of Ferrari", "Pure Stock Challenge")
        )
        assertEquals("Spirit of Ferrari", Rr3Localization.resolve("series_title_spirit_of_ferrari", lookup))
        assertEquals("Pure Stock Challenge", Rr3Localization.resolve("STREAM_PURE_STOCK_CHALLENGE_TITLE", lookup))
    }

    @Test
    fun parallelTablesPreserveBlankRowsInsteadOfShiftingNames() {
        val lookup = Rr3Localization.buildEnglishLookup(
            listOf("KEY_ONE", "", "KEY_THREE"),
            listOf("First name", "", "Third name")
        )
        assertEquals("First name", Rr3Localization.resolve("KEY_ONE", lookup))
        assertEquals("Third name", Rr3Localization.resolve("KEY_THREE", lookup))
    }

    @Test
    fun parsesInlineKeyValueRowsAndIgnoresBomAndNul() {
        val lookup = Rr3Localization.buildEnglishLookup(
            listOf("\uFEFFINLINE_KEY\tInline English\u0000", "SECOND_KEY"),
            listOf("", "Second English")
        )
        assertEquals("Inline English", Rr3Localization.resolve("inline_key", lookup))
        assertEquals("Second English", Rr3Localization.resolve("SECOND_KEY", lookup))
    }

    @Test
    fun readableFallbackRemovesInternalPrefixesAndSuffixes() {
        assertEquals("Pure Stock Challenge", Rr3Localization.fallbackName("STREAM_PURE_STOCK_CHALLENGE_TITLE"))
        assertEquals("Porsche 50", Rr3Localization.fallbackName("SERIES_TITLE_PORCHE50"))
        assertEquals("Spirit of Ferrari", Rr3Localization.fallbackName("SERIES_TITLE_SPIRIT_OF_FERRARI"))
        assertEquals("Custom Cup", Rr3Localization.fallbackName("SERIES_TITLE_CUSTOM_CUP_42"))
        assertEquals("F1 2026", Rr3Localization.fallbackName("SERIES_TITLE_F1_2026_177"))
        assertEquals("The Gauntlet Season 4 Boss", Rr3Localization.fallbackName("THE_GAUNTLET_SEASON_4_BOSS"))
        assertTrue(Rr3Localization.fallbackName("").isNotBlank())
    }
}
