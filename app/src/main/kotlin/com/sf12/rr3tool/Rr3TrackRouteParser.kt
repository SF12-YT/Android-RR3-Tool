package com.sf12.rr3tool

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

internal data class TrackRoutePoint(
    val xMeters: Double,
    val zMeters: Double,
    val distanceMeters: Double,
    val estimatedSpeedKmh: Double
)

internal data class TrackRoutePath(
    val sectionName: String,
    val points: List<TrackRoutePoint>,
    val lengthMeters: Double
)

internal data class TrackAiMetadata(
    val version: Int,
    val trackName: String,
    val primaryRecordCount: Int,
    val secondaryRecordCount: Int
)

internal data class TrackTelemetrySample(
    val distanceMeters: Double,
    val elapsedSeconds: Double,
    val speedKmh: Double,
    val throttleFraction: Double,
    val brakeFraction: Double,
    val longitudinalG: Double,
    val lateralG: Double
)

internal data class TrackTelemetryLap(
    val samples: List<TrackTelemetrySample>,
    val totalSeconds: Double
)

internal object Rr3TrackRouteParser {
    private const val SPLINE_MAGIC = 0xffff
    private const val SPLINE_VERSION = 10
    private const val SPLINE_RECORD_BYTES = 26
    private const val COORDINATE_UNITS_PER_METRE = 16.0
    private const val DISTANCE_UNITS_PER_METRE = 256.0
    private const val MAX_SECTION_COUNT = 32
    private const val MAX_POINT_COUNT = 100_000

    private data class RawSplinePoint(
        val x: Int,
        val z: Int,
        val distanceUnitsLow: Int,
        val distanceUnitsHigh: Int
    ) {
        val distanceMeters: Double
            get() = (((distanceUnitsHigh and 0xffff).toLong() shl 16) or
                (distanceUnitsLow and 0xffff).toLong()) / DISTANCE_UNITS_PER_METRE
    }

    private data class RawSplineDocument(
        val hash: String,
        val sections: Map<String, List<RawSplinePoint>>
    )

    fun parseSpline(bytes: ByteArray): TrackRoutePath? = runCatching {
        val document = parseSplineDocument(bytes) ?: return null
        val points = document.sections["ai_spline"].orEmpty()
        if (points.size < 5) return null

        val cumulative = points.map { it.distanceMeters }
        val hasCumulativeDistance = cumulative.last() > cumulative.first() &&
            cumulative.zipWithNext().all { (a, b) -> b + 1e-6 >= a }

        val base = points.mapIndexed { index, point ->
            val distance = if (hasCumulativeDistance) {
                point.distanceMeters
            } else {
                if (index == 0) 0.0 else {
                    val previous = points[index - 1]
                    val dx = (point.x - previous.x) / COORDINATE_UNITS_PER_METRE
                    val dz = (point.z - previous.z) / COORDINATE_UNITS_PER_METRE
                    points.take(index).zipWithNext().sumOf { (left, right) ->
                        hypot(
                            (right.x - left.x) / COORDINATE_UNITS_PER_METRE,
                            (right.z - left.z) / COORDINATE_UNITS_PER_METRE
                        )
                    }
                }
            }
            TrackRoutePoint(
                xMeters = point.x / COORDINATE_UNITS_PER_METRE,
                zMeters = point.z / COORDINATE_UNITS_PER_METRE,
                distanceMeters = distance,
                estimatedSpeedKmh = 0.0
            )
        }
        val length = base.last().distanceMeters - base.first().distanceMeters
        TrackRoutePath("ai_spline", base, length)
    }.getOrNull()

    fun parseAiMetadata(decodedBytes: ByteArray): TrackAiMetadata? = runCatching {
        if (decodedBytes.size < 16) return null
        val buffer = ByteBuffer.wrap(decodedBytes).order(ByteOrder.LITTLE_ENDIAN)
        val version = buffer.int
        if (version != 6) return null
        val nameLength = buffer.int
        if (nameLength !in 1..256 || nameLength > buffer.remaining() - 8) return null
        val nameBytes = ByteArray(nameLength)
        buffer.get(nameBytes)
        val name = String(nameBytes, StandardCharsets.UTF_8).trimEnd('\u0000')
        if (name.isBlank() || name.any { it.isISOControl() }) return null
        val primaryCount = buffer.int
        val secondaryCount = buffer.int
        if (primaryCount !in 0..MAX_POINT_COUNT ||
            secondaryCount !in 0..MAX_POINT_COUNT
        ) return null
        TrackAiMetadata(version, name, primaryCount, secondaryCount)
    }.getOrNull()

    fun estimateCorneringSpeeds(
        path: TrackRoutePath,
        lateralGripG: Double,
        maximumSpeedKmh: Double
    ): TrackRoutePath? {
        if (path.points.size < 5 ||
            !lateralGripG.isFinite() || lateralGripG <= 0.0 ||
            !maximumSpeedKmh.isFinite() || maximumSpeedKmh <= 0.0
        ) return null

        val source = path.points
        val count = source.size
        val maxSpeedMps = maximumSpeedKmh / 3.6
        val lateralAcceleration = lateralGripG.coerceIn(0.2, 3.0) * 9.80665
        val rawSpeeds = DoubleArray(count)

        for (index in source.indices) {
            val p0 = source[(index - 2 + count) % count]
            val p1 = source[index]
            val p2 = source[(index + 2) % count]
            val sideA = hypot(p1.xMeters - p0.xMeters, p1.zMeters - p0.zMeters)
            val sideB = hypot(p2.xMeters - p1.xMeters, p2.zMeters - p1.zMeters)
            val sideC = hypot(p2.xMeters - p0.xMeters, p2.zMeters - p0.zMeters)
            val twiceArea = abs(
                (p1.xMeters - p0.xMeters) * (p2.zMeters - p0.zMeters) -
                    (p1.zMeters - p0.zMeters) * (p2.xMeters - p0.xMeters)
            )
            val radius = if (twiceArea <= 1e-6) {
                Double.POSITIVE_INFINITY
            } else {
                sideA * sideB * sideC / (2.0 * twiceArea)
            }
            val speed = if (!radius.isFinite()) maxSpeedMps else {
                sqrt((lateralAcceleration * radius).coerceAtLeast(0.0))
            }
            rawSpeeds[index] = speed.coerceIn(0.0, maxSpeedMps)
        }

        // A small circular moving average removes one-sample spikes while
        // preserving the location and order of the actual AI spline points.
        val smoothed = DoubleArray(count) { index ->
            var total = 0.0
            for (offset in -2..2) {
                total += rawSpeeds[(index + offset + count) % count]
            }
            total / 5.0
        }
        val estimated = source.mapIndexed { index, point ->
            point.copy(estimatedSpeedKmh = smoothed[index] * 3.6)
        }
        return path.copy(points = estimated)
    }


    /**
     * Builds a closed-lap telemetry replay from the spline's curvature speed
     * limits and the vehicle's calibrated longitudinal acceleration/braking
     * curves. These are modelled values, not RR3 sensor telemetry.
     *
     * accelerationProfile uses (elapsed seconds, speed mph), matching
     * Rr3EditorLogic.longitudinalSpeedProfile().
     */
    fun simulateLap(
        path: TrackRoutePath,
        accelerationProfile: List<Pair<Double, Double>>,
        brakingDistanceFeet: Double,
        speedLimitFraction: Double = 1.0
    ): TrackTelemetryLap? = runCatching {
        val source = path.points
        if (source.size < 5 || accelerationProfile.size < 2 ||
            !brakingDistanceFeet.isFinite() || brakingDistanceFeet <= 0.0 ||
            !speedLimitFraction.isFinite() || speedLimitFraction !in 0.5..1.0
        ) return null

        val accelerationCurve = accelerationProfile.zipWithNext().mapNotNull { (before, after) ->
            val deltaTime = after.first - before.first
            val deltaSpeed = (after.second - before.second) * 0.44704
            val acceleration = deltaSpeed / deltaTime
            if (!deltaTime.isFinite() || deltaTime <= 0.0 ||
                !acceleration.isFinite() || acceleration <= 0.0
            ) null else ((before.second + after.second) * 0.5) to acceleration
        }.sortedBy { it.first }
        if (accelerationCurve.isEmpty()) return null

        fun maximumAcceleration(speedMps: Double): Double {
            val speedMph = speedMps / 0.44704
            if (speedMph <= accelerationCurve.first().first) return accelerationCurve.first().second
            for (index in 1 until accelerationCurve.size) {
                val lower = accelerationCurve[index - 1]
                val upper = accelerationCurve[index]
                if (speedMph <= upper.first) {
                    val span = upper.first - lower.first
                    if (span <= 1e-9) return upper.second
                    val fraction = ((speedMph - lower.first) / span).coerceIn(0.0, 1.0)
                    return lower.second + (upper.second - lower.second) * fraction
                }
            }
            return accelerationCurve.last().second
        }

        val brakingDistanceMeters = brakingDistanceFeet * 0.3048
        val sixtyMphMps = 60.0 * 0.44704
        val maximumBraking = (sixtyMphMps * sixtyMphMps /
            (2.0 * brakingDistanceMeters)).coerceIn(1.0, 25.0)

        val count = source.size
        val segmentDistances = DoubleArray(count) { index ->
            val current = source[index]
            val next = source[(index + 1) % count]
            val geometric = hypot(next.xMeters - current.xMeters, next.zMeters - current.zMeters)
            val recorded = if (index < count - 1) {
                next.distanceMeters - current.distanceMeters
            } else 0.0
            (if (recorded.isFinite() && recorded > 0.05) recorded else geometric)
                .coerceAtLeast(0.25)
        }
        val speeds = DoubleArray(count) { index ->
            (source[index].estimatedSpeedKmh * speedLimitFraction / 3.6).coerceIn(0.5, 120.0)
        }

        // Repeated cyclic forward/backward passes make the speed at the start
        // and finish consistent, rather than treating the spline as a one-way
        // straight line with an artificial acceleration at the start.
        repeat(5) {
            for (index in 0 until count) {
                val next = (index + 1) % count
                val acceleration = maximumAcceleration(speeds[index])
                val reachable = kotlin.math.sqrt(
                    (speeds[index] * speeds[index] +
                        2.0 * acceleration * segmentDistances[index]).coerceAtLeast(0.0)
                )
                if (speeds[next] > reachable) speeds[next] = reachable
            }
            for (index in count - 1 downTo 0) {
                val next = (index + 1) % count
                val reachable = kotlin.math.sqrt(
                    (speeds[next] * speeds[next] +
                        2.0 * maximumBraking * segmentDistances[index]).coerceAtLeast(0.0)
                )
                if (speeds[index] > reachable) speeds[index] = reachable
            }
        }

        val samples = ArrayList<TrackTelemetrySample>(count)
        var elapsed = 0.0
        for (index in 0 until count) {
            val previous = source[(index - 1 + count) % count]
            val point = source[index]
            val next = source[(index + 1) % count]
            val nextIndex = (index + 1) % count
            val beforeIndex = (index - 1 + count) % count

            val sideA = hypot(point.xMeters - previous.xMeters, point.zMeters - previous.zMeters)
            val sideB = hypot(next.xMeters - point.xMeters, next.zMeters - point.zMeters)
            val sideC = hypot(next.xMeters - previous.xMeters, next.zMeters - previous.zMeters)
            val cross = (point.xMeters - previous.xMeters) * (next.zMeters - previous.zMeters) -
                (point.zMeters - previous.zMeters) * (next.xMeters - previous.xMeters)
            val radius = if (abs(cross) <= 1e-7) Double.POSITIVE_INFINITY
                else sideA * sideB * sideC / (2.0 * abs(cross))
            val lateralG = if (radius.isFinite() && radius > 1e-4) {
                (if (cross >= 0.0) 1.0 else -1.0) *
                    (speeds[index] * speeds[index] / radius / 9.80665)
            } else 0.0

            val distance = segmentDistances[index]
            val nextSpeed = speeds[nextIndex]
            val longitudinalAcceleration = (nextSpeed * nextSpeed -
                speeds[index] * speeds[index]) / (2.0 * distance)
            val throttle = if (longitudinalAcceleration > 0.15) {
                (longitudinalAcceleration / maximumAcceleration(speeds[index])).coerceIn(0.0, 1.0)
            } else 0.0
            val brake = if (longitudinalAcceleration < -0.15) {
                (-longitudinalAcceleration / maximumBraking).coerceIn(0.0, 1.0)
            } else 0.0
            val averageSpeed = ((speeds[index] + nextSpeed) * 0.5).coerceAtLeast(0.5)
            val deltaTime = distance / averageSpeed

            samples += TrackTelemetrySample(
                distanceMeters = point.distanceMeters,
                elapsedSeconds = elapsed,
                speedKmh = speeds[index] * 3.6,
                throttleFraction = throttle,
                brakeFraction = brake,
                longitudinalG = (longitudinalAcceleration / 9.80665).coerceIn(-8.0, 8.0),
                lateralG = lateralG.coerceIn(-8.0, 8.0)
            )
            elapsed += deltaTime
        }
        if (samples.any {
                !it.elapsedSeconds.isFinite() || !it.speedKmh.isFinite() ||
                    !it.throttleFraction.isFinite() || !it.brakeFraction.isFinite() ||
                    !it.longitudinalG.isFinite() || !it.lateralG.isFinite()
            } || !elapsed.isFinite() || elapsed <= 0.0
        ) return null
        TrackTelemetryLap(samples, elapsed)
    }.getOrNull()

    private fun parseSplineDocument(bytes: ByteArray): RawSplineDocument? = runCatching {
        if (bytes.size < 44) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buffer.short.toInt() and 0xffff
        val version = buffer.short.toInt() and 0xffff
        if (magic != SPLINE_MAGIC || version != SPLINE_VERSION) return null

        val hashLength = buffer.int
        if (hashLength !in 1..128 || hashLength > buffer.remaining() - 2) return null
        val hashBytes = ByteArray(hashLength)
        buffer.get(hashBytes)
        val hash = String(hashBytes, StandardCharsets.US_ASCII)
        val sectionCount = buffer.short.toInt() and 0xffff
        if (sectionCount !in 1..MAX_SECTION_COUNT) return null

        val sections = linkedMapOf<String, List<RawSplinePoint>>()
        repeat(sectionCount) {
            if (buffer.remaining() < 6) return null
            val nameLength = buffer.int
            if (nameLength !in 1..128 || nameLength > buffer.remaining() - 2) return null
            val nameBytes = ByteArray(nameLength)
            buffer.get(nameBytes)
            val name = String(nameBytes, StandardCharsets.UTF_8)
            if (name.isBlank() || name.any { it.isISOControl() }) return null
            val pointCount = buffer.short.toInt() and 0xffff
            if (pointCount !in 1..MAX_POINT_COUNT) return null
            val payloadBytes = pointCount.toLong() * SPLINE_RECORD_BYTES
            if (payloadBytes > buffer.remaining().toLong()) return null

            val points = ArrayList<RawSplinePoint>(pointCount)
            repeat(pointCount) {
                val x = buffer.int
                val z = buffer.int
                buffer.int // Per-point track parameter; retained in the source, not needed for the map.
                buffer.short // Per-point heading/shape field.
                buffer.short
                buffer.short
                buffer.short
                buffer.short
                val distanceLow = buffer.short.toInt() and 0xffff
                val distanceHigh = buffer.short.toInt() and 0xffff
                points += RawSplinePoint(x, z, distanceLow, distanceHigh)
            }
            if (sections.put(name, points) != null) return null
        }
        if (buffer.hasRemaining()) return null
        RawSplineDocument(hash, sections)
    }.getOrNull()
}
