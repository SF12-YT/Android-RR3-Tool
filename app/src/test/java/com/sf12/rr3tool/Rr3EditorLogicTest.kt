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
    fun careerTierPlaceholdersAreExpandedAndNamesRemainReadable() {
        assertEquals(
            "TIER 1",
            Rr3EditorLogic.formatCareerTierName("Tier Name Numbered", "TIER [tier_num...]", 0)
        )
        assertEquals(
            "TIER 3",
            Rr3EditorLogic.formatCareerTierName("Tier Name Numbered", "TIER [tier_num...]", 2)
        )
        assertEquals(
            "TIER 2",
            Rr3EditorLogic.formatCareerTierName("", "Tier Name Numbered • TIER [tier_num", 1)
        )
        assertEquals(
            "TIER 4",
            Rr3EditorLogic.formatCareerTierName("Tier Name Numbered • TIER [tier_num", "", 3)
        )
    }

    @Test
    fun careerMenuLabelsHideGenericTemplatePrefixes() {
        assertEquals("Formula 1", Rr3EditorLogic.cleanCareerMenuLabel("Group Formula 1", "class"))
        assertEquals("Formula 1", Rr3EditorLogic.cleanCareerMenuLabel("Group Name Numbered • Formula 1", "class"))
        assertEquals("2026", Rr3EditorLogic.cleanCareerMenuLabel("Season Name Numbered • 2026", "variant"))
        assertEquals("Night", Rr3EditorLogic.cleanCareerMenuLabel("Season/Variant Night", "variant"))
        assertEquals("Night", Rr3EditorLogic.cleanCareerMenuLabel("Variant Night", "variant"))
    }

    @Test
    fun vehicleMetricComparisonNormalizesHigherAndLowerIsBetterValues() {
        assertEquals(100.0, Rr3EditorLogic.comparisonScorePercent(200.0, 180.0, true)!!, 1e-9)
        assertEquals(90.0, Rr3EditorLogic.comparisonScorePercent(180.0, 200.0, true)!!, 1e-9)
        assertEquals(100.0, Rr3EditorLogic.comparisonScorePercent(3.0, 4.0, false)!!, 1e-9)
        assertEquals(75.0, Rr3EditorLogic.comparisonScorePercent(4.0, 3.0, false)!!, 1e-9)
    }

    @Test
    fun trackLapEstimateUsesAverageSpeedFractionAndRejectsInvalidInputs() {
        assertEquals(
            5.0 / (100.0 * 1.609344 * 0.5) * 3600.0,
            Rr3EditorLogic.estimateLapSeconds(5.0, 100.0, 0.5)!!,
            1e-9
        )
        assertEquals(null, Rr3EditorLogic.estimateLapSeconds(0.0, 100.0, 0.5))
        assertEquals(null, Rr3EditorLogic.estimateLapSeconds(5.0, 100.0, 1.0))
    }

    @Test
    fun longitudinalSpeedProfileMatchesStoredZeroToSixtyTime() {
        val profile = Rr3EditorLogic.longitudinalSpeedProfile(
            weightLb = 3400.0,
            powerHp = 500.0,
            gripG = 1.2,
            zeroToSixtySeconds = 3.8,
            topSpeedMph = 190.0
        )
        assertTrue(profile != null && profile.size > 50)
        assertEquals(0.0, profile!!.first().second, 1e-9)
        assertEquals(190.0, profile.last().second, 1e-9)
        assertTrue(profile.zipWithNext().all { (a, b) ->
            b.first > a.first && b.second > a.second
        })
        assertEquals(3.8, Rr3EditorLogic.timeAtSpeed(profile, 60.0)!!, 0.015)
    }

    @Test
    fun brakingProfileEndsAtZeroAndUsesOfficialStoppingDistance() {
        val profile = Rr3EditorLogic.brakingSpeedProfile(110.0)
        assertEquals(0.0, profile!!.last().second, 1e-9)
        assertEquals(60.0, profile.first().second, 1e-9)
        val stopSeconds = profile.last().first
        val initialFps = 60.0 * 5280.0 / 3600.0
        assertEquals(2.0 * 110.0 / initialFps, stopSeconds, 1e-9)
    }

    @Test
    fun integratedLapEstimateAccountsForAccelerationBrakingAndCruiseDistance() {
        val profile = Rr3EditorLogic.longitudinalSpeedProfile(
            weightLb = 3400.0,
            powerHp = 500.0,
            gripG = 1.2,
            zeroToSixtySeconds = 3.8,
            topSpeedMph = 190.0
        )!!
        val estimate = Rr3EditorLogic.estimateLapTimeByIntegration(
            trackDistanceKm = 6.213,
            accelerationProfile = profile,
            brakingDistanceFeet = 110.0,
            effectiveCornerSpeedFraction = 0.65
        )
        assertTrue(estimate != null)
        assertTrue(estimate!!.totalSeconds > estimate.accelerationSeconds + estimate.brakingSeconds)
        val travelled = estimate.accelerationDistanceMeters +
            estimate.brakingDistanceMeters +
            estimate.cruiseSpeedMph * 0.44704 * estimate.cruiseSeconds
        assertEquals(6213.0, travelled, 1e-5)
        assertEquals(null, Rr3EditorLogic.estimateLapTimeByIntegration(
            0.01, profile, 110.0, 0.65
        ))
    }

    @Test
    fun trackVariantsShareOneBaseNameAndUseReadableLabels() {
        assertEquals(
            "Mount Panorama",
            Rr3EditorLogic.trackBaseName("Mount Panorama Night", "mount_panorama", "Night")
        )
        assertEquals(
            "Berlin",
            Rr3EditorLogic.trackBaseName("Berlin morning morning", "berlin", "Morning")
        )
        assertEquals(
            "Berlin",
            Rr3EditorLogic.trackBaseName("Berlin (Morning) morning", "berlin", "Morning")
        )
        assertEquals("Berlin", Rr3EditorLogic.trackBaseName("Berlin morning morning", "berlin", ""))
        assertEquals("Berlin", Rr3EditorLogic.trackBaseName("Berlin (Morning) morning", "berlin", "Dawn"))
        assertEquals("Berlin", Rr3EditorLogic.trackBaseName("Berlin_night_morning", "berlin", ""))
        assertEquals("Circuit of the Americas", Rr3EditorLogic.trackBaseName(
            "Circuit of the Americas afternoon morning", "cota", ""
        ))
        assertEquals("Circuit of the Americas Club", Rr3EditorLogic.trackBaseName(
            "Circuit of the Americas Club night", "cota_club", ""
        ))
        assertEquals("Circuit of the Americas GP", Rr3EditorLogic.trackBaseName(
            "Circuit of the Americas GP sunset", "cota_gp", ""
        ))
        assertEquals(
            "Mount Panorama",
            Rr3EditorLogic.trackBaseName("", "tracks/data/mount_panorama", "Day")
        )
        assertEquals(0, Rr3EditorLogic.trackTimeSortOrder("Day"))
        assertTrue(
            Rr3EditorLogic.trackTimeSortOrder("Morning") <
                Rr3EditorLogic.trackTimeSortOrder("Night")
        )
        assertEquals(
            "Mount Panorama Night",
            Rr3EditorLogic.formatTrackVariantName("Mount Panorama", "Night", "Grand Prix", false)
        )
        assertEquals(
            "Mount Panorama Night Grand Prix",
            Rr3EditorLogic.formatTrackVariantName("Mount Panorama", "Night", "Grand Prix", true)
        )
    }

    @Test
    fun speedProgressionIsMonotonicAndEndsAtMaximumSpeed() {
        val speeds = Rr3EditorLogic.speedAtGearChanges(
            200.0, 10000.0, 9000.0, listOf(3.0, 2.0, 1.5, 1.0)
        )
        val expected = listOf(60.0, 90.0, 120.0, 200.0)
        assertEquals(expected.size, speeds?.size)
        expected.zip(speeds.orEmpty()).forEach { (expectedSpeed, actualSpeed) ->
            assertEquals(expectedSpeed, actualSpeed, 1e-9)
        }
        assertTrue(speeds!!.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(
            null,
            Rr3EditorLogic.speedAtGearChanges(0.0, 10000.0, 9000.0, listOf(3.0, 2.0))
        )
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
