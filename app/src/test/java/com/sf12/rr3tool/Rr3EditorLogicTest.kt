package com.sf12.rr3tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Rr3EditorLogicTest {
    @Test
    fun donorChoicesSortByBrandThenYearThenVehicleName() {
        val values = listOf(
            VehicleDonorSortKey("late", "Zenith", "2024 Zenith Z"),
            VehicleDonorSortKey("new", "Apex", "2025 Apex R"),
            VehicleDonorSortKey("old", "Apex", "2021 Apex S"),
            VehicleDonorSortKey("middle", "Apex", "2023 Apex A")
        )
        assertEquals(
            listOf("old", "middle", "new", "late"),
            Rr3EditorLogic.sortVehicleDonors(values).map { it.value }
        )
    }

    @Test
    fun unknownYearIsSortedAfterKnownYearsWithinBrand() {
        val values = listOf(
            VehicleDonorSortKey("unknown", "Apex", "Apex Concept"),
            VehicleDonorSortKey("known", "Apex", "2022 Apex R")
        )
        assertEquals(
            listOf("known", "unknown"),
            Rr3EditorLogic.sortVehicleDonors(values).map { it.value }
        )
    }

    @Test
    fun donorSearchMatchesEveryTokenAcrossBrandYearNameAndPath() {
        val choice = VehicleDonorSortKey(
            "car", "Porsche", "2022 Porsche 911 GT3", "vehicles/991_gt3/991.bin.nct"
        )
        assertTrue(Rr3EditorLogic.matchesVehicleQuery(choice, "porsche"))
        assertTrue(Rr3EditorLogic.matchesVehicleQuery(choice, "2022 911"))
        assertTrue(Rr3EditorLogic.matchesVehicleQuery(choice, "porsche 991_gt3"))
        assertFalse(Rr3EditorLogic.matchesVehicleQuery(choice, "porsche ferrari"))
        assertTrue(Rr3EditorLogic.matchesVehicleQuery(choice, "  "))
    }

    @Test
    fun genericSearchRequiresAllTermsButAllowsThemAcrossFields() {
        assertTrue(Rr3EditorLogic.matchesTextQuery(
            listOf("Suzuka Circuit", "Japan", "tracks/data/track_04.bin.nct"),
            "suzuka japan"
        ))
        assertTrue(Rr3EditorLogic.matchesTextQuery(
            listOf("2023 Porsche 911 GT3", "991_gt3"),
            "porsche 991_gt3"
        ))
        assertFalse(Rr3EditorLogic.matchesTextQuery(
            listOf("Suzuka Circuit", "Japan"),
            "suzuka monaco"
        ))
        assertTrue(Rr3EditorLogic.matchesTextQuery(listOf("Anything"), "  "))
    }

    @Test
    fun fingerprintsDetectExternalChangesAndAcceptCaseDifferences() {
        val original = "RR3 original data".toByteArray()
        val changed = "RR3 newer data".toByteArray()
        val fingerprint = Rr3EditorLogic.sha256(original)
        assertTrue(Rr3EditorLogic.fingerprintMatches(fingerprint, original))
        assertTrue(Rr3EditorLogic.fingerprintMatches(fingerprint.uppercase(), original))
        assertFalse(Rr3EditorLogic.fingerprintMatches(fingerprint, changed))
        assertFalse(Rr3EditorLogic.fingerprintMatches("", original))
    }

    @Test
    fun emptyFileHasStableSha256Fingerprint() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Rr3EditorLogic.sha256(byteArrayOf())
        )
    }

    @Test
    fun depotPathsRejectTraversalAndAbsolutePaths() {
        assertTrue(Rr3EditorLogic.isSafeDepotRelativePath("vehicles/data/car.bin.nct"))
        assertFalse(Rr3EditorLogic.isSafeDepotRelativePath("../outside.bin"))
        assertFalse(Rr3EditorLogic.isSafeDepotRelativePath("vehicles/../outside.bin"))
        assertFalse(Rr3EditorLogic.isSafeDepotRelativePath("/absolute.bin"))
        assertFalse(Rr3EditorLogic.isSafeDepotRelativePath("vehicles\\data\\car.bin"))
    }
}
