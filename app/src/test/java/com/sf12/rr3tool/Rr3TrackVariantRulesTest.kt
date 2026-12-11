package com.sf12.rr3tool

import org.junit.Assert.assertEquals
import org.junit.Test

class Rr3TrackVariantRulesTest {
    private data class Variant(
        val id: String,
        val name: String,
        val folder: String,
        val time: String,
        val layout: String
    )

    private fun collapse(items: List<Variant>) =
        Rr3TrackVariantRules.collapseTimeOfDayDuplicates(
            items,
            name = { it.name },
            folder = { it.folder },
            time = { it.time },
            layout = { it.layout }
        )

    @Test
    fun removesOnlyTimeOfDayDuplicatesAndKeepsDifferentLayouts() {
        val items = listOf(
            Variant("gp-night", "Monza GP Night", "Tracks/monza", "Night", "GP"),
            Variant("jr-dusk", "Monza Jr Dusk", "Tracks/monza", "Dusk", "Jr"),
            Variant("gp-day", "Monza GP Day", "Tracks/monza", "Day", "GP"),
            Variant("jr-day", "Monza Jr Day", "Tracks/monza", "Day", "Jr"),
            Variant("gp-dusk", "Monza GP Dusk", "Tracks/monza", "Dusk", "GP")
        )

        assertEquals(
            listOf("gp-day", "jr-day"),
            collapse(items).map { it.id }
        )
    }

    @Test
    fun doesNotCollapseDifferentFoldersThatShareTheSameDisplayName() {
        val items = listOf(
            Variant("monza", "Monza GP Day", "Tracks/monza", "Day", "GP"),
            Variant("monza-jr", "Monza GP Day", "Tracks/monza_jr", "Day", "GP")
        )
        assertEquals(listOf("monza", "monza-jr"), collapse(items).map { it.id })
    }

    @Test
    fun collapsesRepeatedKnownTimeSuffixesEvenWithoutMetadata() {
        val suffixes = listOf("afternoon", "morning", "sunset", "night", "dawn")
        for (suffix in suffixes) {
            val items = listOf(
                Variant("double", "Berlin $suffix $suffix", "Tracks/berlin", "", ""),
                Variant("single", "Berlin $suffix", "Tracks/berlin", "", "")
            )
            assertEquals(1, collapse(items).size)
        }
    }

    @Test
    fun groupsCotaLayoutsAcrossFoldersAndKeepsClubSeparateFromGp() {
        val items = listOf(
            Variant("gp-night", "Circuit of the Americas GP night", "Tracks/cota_gp", "night", ""),
            Variant("club-dawn", "Circuit of the Americas Club dawn", "Tracks/cota_club", "dawn", ""),
            Variant("gp-morning", "Circuit of the Americas GP morning", "Tracks/circuit_of_the_americas_gp", "morning", ""),
            Variant("club-morning", "Circuit of the Americas Club morning", "Tracks/circuit_of_the_americas_club", "morning", "")
        )
        assertEquals(
            listOf("gp-morning", "club-morning"),
            collapse(items).map { it.id }
        )
    }

    @Test
    fun keepsOneAvailableTimeVariantAndPrefersDayWhenPresent() {
        val duskAndNight = listOf(
            Variant("night", "Spa Night", "Tracks/spa", "Night", ""),
            Variant("dusk", "Spa Dusk", "Tracks/spa", "Dusk", "")
        )
        assertEquals(listOf("dusk"), collapse(duskAndNight).map { it.id })

        val dayAndNight = listOf(
            Variant("night", "Spa Night", "Tracks/spa", "Night", ""),
            Variant("day", "Spa Day", "Tracks/spa", "Day", "")
        )
        assertEquals(listOf("day"), collapse(dayAndNight).map { it.id })

        val single = listOf(Variant("only", "Bathurst", "Tracks/bathurst", "Day", ""))
        assertEquals(single, collapse(single))
    }
}
