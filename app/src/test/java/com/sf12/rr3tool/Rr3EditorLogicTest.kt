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
    fun depotPathsRejectTraversalAndAbsolutePaths() {
        assertTrue(Rr3EditorLogic.isSafeDepotRelativePath("vehicles/data/car.bin.nct"))
        assertFalse(Rr3EditorLogic.isSafeDepotRelativePath("../outside.bin"))
        assertFalse(Rr3EditorLogic.isSafeDepotRelativePath("vehicles/../outside.bin"))
        assertFalse(Rr3EditorLogic.isSafeDepotRelativePath("/absolute.bin"))
        assertFalse(Rr3EditorLogic.isSafeDepotRelativePath("vehicles\\data\\car.bin"))
    }
}
