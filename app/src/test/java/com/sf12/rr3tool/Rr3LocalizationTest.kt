package com.sf12.rr3tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    @Test
    fun mismatchedParallelTablesNeverGuessAnOffset() {
        val lookup = Rr3Localization.buildEnglishLookup(
            listOf("KEY_ONE", "KEY_TWO", "KEY_THREE"),
            listOf("Unrelated prefix", "Translation for key one", "Translation for key two", "Translation for key three")
        )

        // A +1 heuristic would make every key appear to resolve, but each
        // result would belong to the following row rather than the key.
        assertNull(Rr3Localization.resolve("KEY_ONE", lookup))
        assertNull(Rr3Localization.resolve("KEY_TWO", lookup))
        assertNull(Rr3Localization.resolve("KEY_THREE", lookup))
    }

    @Test
    fun mismatchedTablesResolveOnlyAnchorVerifiedStockF1HubRows() {
        val keys = listOf(
            "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_TITLE",
            "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_BLURB",
            "GAMETEXT_F1_HUB_2024_SEASON_CARD_TITLE",
            "GAMETEXT_F1_HUB_2024_SEASON_CARD_BLURB",
            "GAMETEXT_F1_HUB_2024_SEASON_SCREEN_NAME",
            "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_SERIES_LOCKED_OWNED",
            "GAMETEXT_RR3_HUB_FORMULA_1_2016_FIELD_1",
            "GAMETEXT_RR3_CUSTOM_SEASON_CARD_FORMULA_1_2016_FIELD_2",
            "GAMETEXT_STREAM_GROUP_RR3_CUSTOM_FORMULA_1",
            "UNRELATED_KEY"
        )
        val values = listOf(
            "2024 SEASON",
            "Take on the 2024 Season of Formula 1®",
            "GRAND PRIX™\\nSPECIAL EVENTS",
            "Prove your skills in these exciting F1® events!",
            "Grand Prix™ Special Events",
            "PLACEHOLDER UNLOCK REQUIREMENTS",
            "A neighbouring custom track name",
            "2016 SEASON",
            "Group Formula 1",
            "An unrelated translation",
            "An extra trailing row"
        )

        val lookup = Rr3Localization.buildEnglishLookup(keys, values)

        assertEquals("2024 SEASON", Rr3Localization.resolve(keys[0], lookup))
        assertEquals("GRAND PRIX™\\nSPECIAL EVENTS", Rr3Localization.resolve(keys[2], lookup))
        assertEquals("Grand Prix™ Special Events", Rr3Localization.resolve(keys[4], lookup))
        assertNull(Rr3Localization.resolve(keys[6], lookup))
        assertEquals("2016 SEASON", Rr3Localization.resolve(keys[7], lookup))
        assertEquals("Group Formula 1", Rr3Localization.resolve(keys[8], lookup))
        assertNull(Rr3Localization.resolve(keys[9], lookup))
    }

    @Test
    fun mismatchedTablesResolveGeneratedSeriesTitleAndDescriptionRows() {
        val keys = listOf(
            "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_TITLE",
            "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_BLURB",
            "GAMETEXT_F1_HUB_2024_SEASON_CARD_TITLE",
            "GAMETEXT_F1_HUB_2024_SEASON_CARD_BLURB",
            "GAMETEXT_F1_HUB_2024_SEASON_SCREEN_NAME",
            "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_SERIES_LOCKED_OWNED",
            "GAMETEXT_SERIES_TITLE_2019_F1_CHAMPION_10000",
            "GAMETEXT_SERIES_DESC_2019_F1_CHAMPION_10000",
            "GAMETEXT_RR3_CUSTOM_HUB_CARD_2019_CHAMPION_FIELD_1",
            "GAMETEXT_RR3_CUSTOM_HUB_CARD_A_CHALLENGING_SERIES_FIELD_2",
            "UNRELATED_KEY"
        )
        val values = listOf(
            "2024 SEASON",
            "Take on the 2024 Season of Formula 1®",
            "GRAND PRIX™\\nSPECIAL EVENTS",
            "Prove your skills in these exciting F1® events!",
            "Grand Prix™ Special Events",
            "PLACEHOLDER UNLOCK REQUIREMENTS",
            "2019 F1 Champion",
            "The 2019 Formula 1 Championship series",
            "2019 CHAMPION SERIES",
            "A custom editable hub-card description",
            "Unrelated translation",
            "Extra trailing row"
        )
        val lookup = Rr3Localization.buildEnglishLookup(keys, values)
        assertEquals("2019 F1 Champion", Rr3Localization.resolve(keys[6], lookup))
        assertEquals("The 2019 Formula 1 Championship series", Rr3Localization.resolve(keys[7], lookup))
        assertEquals("2019 CHAMPION SERIES", Rr3Localization.resolve(keys[8], lookup))
        assertEquals("A custom editable hub-card description", Rr3Localization.resolve(keys[9], lookup))
        assertNull(Rr3Localization.resolve(keys[10], lookup))
    }

    @Test
    fun mismatchedF1TablesWithoutVerifiedAnchorsStillDoNotGuess() {
        val lookup = Rr3Localization.buildEnglishLookup(
            listOf(
                "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_TITLE",
                "GAMETEXT_F1_HUB_2024_SEASON_CARD_TITLE"
            ),
            listOf("Wrong row", "Wrong second row", "Extra row")
        )
        assertNull(Rr3Localization.resolve(
            "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_TITLE", lookup
        ))
    }

    @Test
    fun inlineRowsRemainResolvableWhenParallelTablesDifferInLength() {
        val lookup = Rr3Localization.buildEnglishLookup(
            listOf("INLINE_KEY=Explicit English", "KEY_TWO"),
            listOf("Unrelated row", "Another unrelated row", "Extra row")
        )
        assertEquals("Explicit English", Rr3Localization.resolve("INLINE_KEY", lookup))
        assertNull(Rr3Localization.resolve("KEY_TWO", lookup))
    }

    @Test
    fun trailingBlankTableRowsDoNotShiftTranslations() {
        val lookup = Rr3Localization.buildEnglishLookup(
            listOf("KEY_ONE", "KEY_TWO", ""),
            listOf("First translation", "Second translation")
        )
        assertEquals("First translation", Rr3Localization.resolve("KEY_ONE", lookup))
        assertEquals("Second translation", Rr3Localization.resolve("KEY_TWO", lookup))
    }

}
