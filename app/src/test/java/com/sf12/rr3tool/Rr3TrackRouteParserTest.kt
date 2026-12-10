package com.sf12.rr3tool

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Rr3TrackRouteParserTest {
    @Test
    fun parsesCountedAiSplineRecordsAndCumulativeDistance() {
        val bytes = syntheticSpline()
        val route = Rr3TrackRouteParser.parseSpline(bytes)
        assertNotNull(route)
        assertEquals("ai_spline", route!!.sectionName)
        assertEquals(8, route.points.size)
        assertEquals(7.0, route.lengthMeters, 1e-6)
        assertEquals(-2.0, route.points[0].xMeters, 1e-6)
        assertEquals(0.0, route.points[0].zMeters, 1e-6)
    }

    @Test
    fun acceptsASingleCircuitNamedSplineSectionWhenAiSplineNameIsAbsent() {
        val route = Rr3TrackRouteParser.parseSpline(syntheticSpline("spa_spline"))
        assertNotNull(route)
        assertEquals("spa_spline", route!!.sectionName)
        assertEquals(8, route.points.size)
    }

    @Test
    fun curvatureEstimatorReturnsFiniteVehicleSpecificSpeeds() {
        val route = Rr3TrackRouteParser.parseSpline(syntheticSpline())!!
        val estimated = Rr3TrackRouteParser.estimateCorneringSpeeds(
            route,
            lateralGripG = 1.2,
            maximumSpeedKmh = 280.0
        )
        assertNotNull(estimated)
        assertTrue(estimated!!.points.all {
            it.estimatedSpeedKmh.isFinite() && it.estimatedSpeedKmh in 0.0..280.0
        })
    }


    @Test
    fun simulatesClosedLapTelemetryFromVehicleAndSplineProfiles() {
        val route = Rr3TrackRouteParser.estimateCorneringSpeeds(
            Rr3TrackRouteParser.parseSpline(syntheticSpline())!!,
            lateralGripG = 1.2,
            maximumSpeedKmh = 280.0
        )!!
        val acceleration = listOf(
            0.0 to 0.0,
            1.0 to 30.0,
            2.0 to 60.0,
            5.0 to 120.0,
            10.0 to 180.0
        )
        val lap = Rr3TrackRouteParser.simulateLap(
            route,
            accelerationProfile = acceleration,
            brakingDistanceFeet = 120.0,
            gripG = 1.2
        )
        assertNotNull(lap)
        assertTrue(lap!!.totalSeconds > 0.0)
        assertEquals(route.points.size, lap.samples.size)
        val reducedSpeedLap = Rr3TrackRouteParser.simulateLap(
            route,
            accelerationProfile = acceleration,
            brakingDistanceFeet = 120.0,
            speedLimitFraction = 0.5,
            gripG = 1.2
        )
        assertNotNull(reducedSpeedLap)
        assertTrue(reducedSpeedLap!!.totalSeconds > lap.totalSeconds)
        val reducedPeakSpeed = reducedSpeedLap.samples.maxOf { it.speedKmh }
        val normalPeakSpeed = lap.samples.maxOf { it.speedKmh }
        assertTrue(
            "Speed limiter must reduce the completed lap speed envelope",
            reducedPeakSpeed < normalPeakSpeed
        )
        assertTrue(lap.samples.all {
            it.speedKmh.isFinite() && it.speedKmh > 0.0 &&
                it.throttleFraction in 0.0..1.0 &&
                it.brakeFraction in 0.0..1.0 &&
                it.longitudinalG.isFinite() && it.lateralG.isFinite()
        })
    }

    @Test
    fun throttleRemainsOpenAtGovernedMaximumSpeed() {
        assertEquals(
            1.0,
            Rr3TrackRouteParser.throttleDemandFraction(
                longitudinalAcceleration = 0.0,
                accelerationLimit = 8.0,
                speedMps = 100.0,
                maximumSpeedMps = 100.0
            ),
            1e-9
        )
        assertEquals(
            0.0,
            Rr3TrackRouteParser.throttleDemandFraction(
                longitudinalAcceleration = -0.5,
                accelerationLimit = 8.0,
                speedMps = 100.0,
                maximumSpeedMps = 100.0
            ),
            1e-9
        )
        assertEquals(
            0.5,
            Rr3TrackRouteParser.throttleDemandFraction(
                longitudinalAcceleration = 4.0,
                accelerationLimit = 8.0,
                speedMps = 50.0,
                maximumSpeedMps = 100.0
            ),
            1e-9
        )
    }

    @Test
    fun usesUpgradedGripAboveThreeGWithoutClamping() {
        val radius = 100.0
        val points = (0 until 16).map { index ->
            val angle = 2.0 * Math.PI * index / 16.0
            TrackRoutePoint(
                xMeters = kotlin.math.cos(angle) * radius,
                zMeters = kotlin.math.sin(angle) * radius,
                distanceMeters = 2.0 * Math.PI * radius * index / 16.0,
                estimatedSpeedKmh = 0.0
            )
        }
        val circularRoute = TrackRoutePath("test", points, 2.0 * Math.PI * radius)
        val stock = Rr3TrackRouteParser.estimateCorneringSpeeds(circularRoute, 3.0, 700.0)!!
        val upgraded = Rr3TrackRouteParser.estimateCorneringSpeeds(circularRoute, 3.375, 700.0)!!
        assertTrue(upgraded.points.zip(stock.points).any { (high, low) ->
            high.estimatedSpeedKmh > low.estimatedSpeedKmh + 0.1
        })
    }

    @Test
    fun deterministicOptimiserReturnsGripValidLapWithGearAndRpmSamples() {
        val route = Rr3TrackRouteParser.estimateCorneringSpeeds(
            Rr3TrackRouteParser.parseSpline(syntheticSpline())!!,
            lateralGripG = 1.2,
            maximumSpeedKmh = 280.0
        )!!
        val acceleration = listOf(
            0.0 to 0.0,
            1.0 to 30.0,
            2.0 to 60.0,
            5.0 to 120.0,
            10.0 to 180.0
        )
        val result = Rr3TrackRouteParser.optimiseLap(
            path = route,
            accelerationProfile = acceleration,
            brakingDistanceFeet = 120.0,
            gripG = 1.2,
            gearShiftSpeedsMph = listOf(45.0, 80.0, 120.0, 180.0),
            shiftRpm = 12_000.0,
            attempts = 9
        )
        assertNotNull(result)
        assertEquals(9, result!!.attempts)
        assertTrue(result.corneringUtilization in 0.70..1.0)
        assertTrue(result.lap.totalSeconds > 0.0)
        assertTrue(result.lap.samples.all { sample ->
            sample.gear in 1..4 &&
                sample.rpm.isFinite() && sample.rpm >= 0.0 &&
                kotlin.math.hypot(sample.longitudinalG, sample.lateralG) <= 1.25
        })
    }

    @Test
    fun readsVersionSixAiHeaderAndTrackIdentity() {
        val bytes = ByteArrayOutputStream().also { stream ->
            val out = DataOutputStream(stream)
            fun intLe(value: Int) {
                out.writeByte(value and 0xff)
                out.writeByte((value ushr 8) and 0xff)
                out.writeByte((value ushr 16) and 0xff)
                out.writeByte((value ushr 24) and 0xff)
            }
            val name = "bathurst-circuit".toByteArray(Charsets.UTF_8)
            intLe(6)
            intLe(name.size)
            out.write(name)
            intLe(541)
            intLe(521)
        }.toByteArray()
        val metadata = Rr3TrackRouteParser.parseAiMetadata(bytes)
        assertNotNull(metadata)
        assertEquals("bathurst-circuit", metadata!!.trackName)
        assertEquals(541, metadata.primaryRecordCount)
        assertEquals(521, metadata.secondaryRecordCount)
    }

    @Test
    fun rejectsTruncatedOrUnsupportedSplineData() {
        assertNull(Rr3TrackRouteParser.parseSpline(byteArrayOf(1, 2, 3)))
        assertNull(Rr3TrackRouteParser.parseSpline(syntheticSpline().copyOf(80)))
    }

    private fun syntheticSpline(sectionName: String = "ai_spline"): ByteArray {
        val bytes = ByteArrayOutputStream()
        fun writeShortLe(value: Int) {
            bytes.write(value and 0xff)
            bytes.write((value ushr 8) and 0xff)
        }
        fun writeIntLe(value: Int) {
            bytes.write(value and 0xff)
            bytes.write((value ushr 8) and 0xff)
            bytes.write((value ushr 16) and 0xff)
            bytes.write((value ushr 24) and 0xff)
        }
        writeShortLe(0xffff)
        writeShortLe(10)
        val hash = "0123456789abcdef0123456789abcdef".toByteArray(Charsets.US_ASCII)
        writeIntLe(hash.size)
        bytes.write(hash)
        writeShortLe(1) // One spline section.
        val name = sectionName.toByteArray(Charsets.UTF_8)
        writeIntLe(name.size)
        bytes.write(name)
        val raw = listOf(
            -2 to 0, -1 to 0, 0 to 0, 1 to 0,
            2 to 0, 2 to 1, 1 to 1, 0 to 1
        )
        writeShortLe(raw.size)
        raw.forEachIndexed { index, (x, z) ->
            writeIntLe(x * 16) // File coordinates use 1/16 metre units.
            writeIntLe(z * 16)
            writeIntLe(index * 5)
            repeat(5) { writeShortLe(0) }
            val distance256 = index * 256
            writeShortLe(distance256 and 0xffff)
            writeShortLe((distance256 ushr 16) and 0xffff)
        }
        return bytes.toByteArray()
    }
}
