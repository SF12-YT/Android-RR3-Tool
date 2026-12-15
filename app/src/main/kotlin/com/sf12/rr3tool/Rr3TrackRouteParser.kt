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
    val lateralG: Double,
    val gear: Int = 1,
    val rpm: Double = 0.0
)

internal data class TrackTelemetryLap(
    val samples: List<TrackTelemetrySample>,
    val totalSeconds: Double
)

internal data class TrackLapOptimisation(
    val lap: TrackTelemetryLap,
    val corneringUtilization: Double,
    val attempts: Int
)

internal object Rr3TrackRouteParser {
    private const val SPLINE_MAGIC = 0xffff
    private const val SPLINE_VERSION = 10
    private const val SPLINE_RECORD_BYTES = 26
    private const val COORDINATE_UNITS_PER_METRE = 16.0
    private const val DISTANCE_UNITS_PER_METRE = 256.0
    private const val MAX_SECTION_COUNT = 32
    private const val MAX_POINT_COUNT = 100_000
    
    /**
     * Estimates driver throttle demand independently of vehicle acceleration.
     * At the car's governed maximum speed, full throttle is still being held
     * even though speed can no longer increase.
     */
    internal fun throttleDemandFraction(
        longitudinalAcceleration: Double,
        accelerationLimit: Double,
        speedMps: Double,
        maximumSpeedMps: Double
    ): Double {
        if (!longitudinalAcceleration.isFinite() || !speedMps.isFinite() ||
            !maximumSpeedMps.isFinite() || maximumSpeedMps <= 0.0
        ) return 0.0
        if (longitudinalAcceleration < -0.15) return 0.0
        val topSpeedTolerance = maxOf(0.5, maximumSpeedMps * 0.01)
        if (speedMps >= maximumSpeedMps - topSpeedTolerance) return 1.0
        if (longitudinalAcceleration > 0.15 && accelerationLimit.isFinite() &&
            accelerationLimit > 1e-6
        ) {
            return (longitudinalAcceleration / accelerationLimit).coerceIn(0.0, 1.0)
        }
        return 0.0
    }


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
        // The canonical RR3 section is ai_spline. Some track-specific
        // files label the sole route section with the circuit name instead;
        // accept an explicitly spline/AI-named section, or a single-section
        // file, without accidentally selecting helper sections in a multi-
        // section document.
        val selectedSection = document.sections.entries.firstOrNull {
            it.key.equals("ai_spline", ignoreCase = true)
        } ?: document.sections.entries
            .filter {
                val key = it.key.lowercase(java.util.Locale.ROOT)
                key.contains("spline") || key == "ai" || key.startsWith("ai_")
            }
            .maxByOrNull { it.value.size }
            ?: document.sections.entries.singleOrNull()
        val sectionName = selectedSection?.key ?: return null
        val points = selectedSection.value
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
        TrackRoutePath(sectionName, base, length)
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
        // RR3's stored grip field is expressed as a G-like traction limit.
        // Do not truncate upgraded cars such as the RB20 at 3.0 G.
        val lateralAcceleration = lateralGripG.coerceIn(0.2, 8.0) * 9.80665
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
            minOf(total / 5.0, rawSpeeds[index])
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
        speedLimitFraction: Double = 1.0,
        gripG: Double = 3.0,
        gearShiftSpeedsMph: List<Double> = emptyList(),
        shiftRpm: Double = 0.0,
        corneringUtilization: Double = 1.0
    ): TrackTelemetryLap? = runCatching {
        val source = path.points
        if (source.size < 5 || accelerationProfile.size < 2 ||
            !brakingDistanceFeet.isFinite() || brakingDistanceFeet <= 0.0 ||
            !speedLimitFraction.isFinite() || speedLimitFraction !in 0.5..1.0 ||
            !gripG.isFinite() || gripG !in 0.2..8.0 ||
            !corneringUtilization.isFinite() || corneringUtilization !in 0.5..1.0 ||
            !shiftRpm.isFinite() || shiftRpm < 0.0 ||
            gearShiftSpeedsMph.any { !it.isFinite() || it <= 0.0 }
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
        // Match estimateCorneringSpeeds() and use a wider sample span.
        // Immediate neighbours magnify small AI-spline point noise into
        // artificial tight corners and unnecessarily low simulated speeds.
        val cornerRadii = DoubleArray(count) { index ->
            val previous = source[(index - 2 + count) % count]
            val point = source[index]
            val next = source[(index + 2) % count]
            val sideA = hypot(point.xMeters - previous.xMeters, point.zMeters - previous.zMeters)
            val sideB = hypot(next.xMeters - point.xMeters, next.zMeters - point.zMeters)
            val sideC = hypot(next.xMeters - previous.xMeters, next.zMeters - previous.zMeters)
            val cross = (point.xMeters - previous.xMeters) * (next.zMeters - previous.zMeters) -
                (point.zMeters - previous.zMeters) * (next.xMeters - previous.xMeters)
            if (abs(cross) <= 1e-7) Double.POSITIVE_INFINITY
            else sideA * sideB * sideC / (2.0 * abs(cross))
        }
        val maximumGripAcceleration = gripG * 9.80665
        val speeds = DoubleArray(count) { index ->
            val estimated = (source[index].estimatedSpeedKmh / 3.6)
                .coerceIn(0.05, 120.0)
            // Keep the tyre-grip cap separate from the user-set speed limiter.
            // Applying the limiter before this min() allowed a local corner cap
            // to override it, so the replay could ignore a reduced speed setting.
            val radius = cornerRadii[index]
            val localGripLimit = if (radius.isFinite() && radius > 1e-4) {
                sqrt(maximumGripAcceleration * radius * corneringUtilization)
            } else 120.0
            minOf(estimated * sqrt(corneringUtilization), localGripLimit)
                .coerceIn(0.05, 120.0)
        }

        // The friction-circle constraint shares the available tyre force
        // between cornering and longitudinal acceleration/braking.
        fun availableLongitudinal(speedMps: Double, index: Int): Double {
            val radius = cornerRadii[index]
            val lateral = if (radius.isFinite() && radius > 1e-4) {
                speedMps * speedMps / radius
            } else 0.0
            return sqrt((maximumGripAcceleration * maximumGripAcceleration -
                lateral * lateral).coerceAtLeast(0.0))
        }
        fun maximumAccelerationAt(speedMps: Double, index: Int): Double =
            minOf(maximumAcceleration(speedMps), availableLongitudinal(speedMps, index))
        fun maximumBrakingAt(speedMps: Double, index: Int): Double =
            minOf(maximumBraking, availableLongitudinal(speedMps, index))

        // Cyclic forward/backward passes solve the speed envelope while
        // keeping combined longitudinal and lateral demand inside RR3 grip.
        repeat(12) {
            for (index in 0 until count) {
                val next = (index + 1) % count
                val acceleration = maximumAccelerationAt(speeds[index], index)
                val reachable = sqrt(
                    (speeds[index] * speeds[index] +
                        2.0 * acceleration * segmentDistances[index]).coerceAtLeast(0.0)
                )
                if (speeds[next] > reachable) speeds[next] = reachable
            }
            for (index in count - 1 downTo 0) {
                val next = (index + 1) % count
                // Evaluate braking against entry speed, not the lower exit speed.
                // Using min(entry, exit) overstates remaining lateral grip while braking.
                val braking = maximumBrakingAt(speeds[index], index)
                val reachable = sqrt(
                    (speeds[next] * speeds[next] +
                        2.0 * braking * segmentDistances[index]).coerceAtLeast(0.0)
                )
                if (speeds[index] > reachable) speeds[index] = reachable
            }
        }

        // Apply the selected replay speed scale after solving the complete
        // cyclic acceleration/braking envelope. Scaling only the initial
        // corner targets let a later forward pass build a higher peak speed
        // on straights because reduced corner speed freed longitudinal grip.
        for (index in speeds.indices) {
            speeds[index] = (speeds[index] * speedLimitFraction).coerceAtLeast(0.05)
        }

        val samples = ArrayList<TrackTelemetrySample>(count)
        var elapsed = 0.0
        for (index in 0 until count) {
            val previous = source[(index - 1 + count) % count]
            val point = source[index]
            val next = source[(index + 1) % count]
            val nextIndex = (index + 1) % count
            val beforeIndex = (index - 1 + count) % count

            val cross = (point.xMeters - previous.xMeters) * (next.zMeters - previous.zMeters) -
                (point.zMeters - previous.zMeters) * (next.xMeters - previous.xMeters)
            val radius = cornerRadii[index]
            val lateralG = if (radius.isFinite() && radius > 1e-4) {
                (if (cross >= 0.0) 1.0 else -1.0) *
                    (speeds[index] * speeds[index] / radius / 9.80665)
            } else 0.0

            val distance = segmentDistances[index]
            val nextSpeed = speeds[nextIndex]
            val longitudinalAcceleration = (nextSpeed * nextSpeed -
                speeds[index] * speeds[index]) / (2.0 * distance)
            val accelerationLimit = maximumAccelerationAt(speeds[index], index)
            val brakingLimit = maximumBrakingAt(speeds[index], index)
            // The acceleration curve uses midpoint samples; its last point is
            // below the actual governed endpoint and caused throttle to drop.
            val maximumVehicleSpeedMps =
                accelerationProfile.last().second * 0.44704 * speedLimitFraction
            val throttle = throttleDemandFraction(
                longitudinalAcceleration,
                accelerationLimit,
                speeds[index],
                maximumVehicleSpeedMps
            )
            val brake = if (longitudinalAcceleration < -0.15 && brakingLimit > 1e-6) {
                (-longitudinalAcceleration / brakingLimit).coerceIn(0.0, 1.0)
            } else 0.0
            val averageSpeed = ((speeds[index] + nextSpeed) * 0.5).coerceAtLeast(0.5)
            val deltaTime = distance / averageSpeed
            val speedMph = speeds[index] / 0.44704
            val validShiftThresholds = gearShiftSpeedsMph.dropLast(1)
            val gear = if (validShiftThresholds.isEmpty()) 1 else {
                1 + validShiftThresholds.count { speedMph >= it }
            }
            val shiftThreshold = gearShiftSpeedsMph.getOrNull((gear - 1).coerceAtLeast(0))
                ?: accelerationCurve.last().first
            val rpm = if (shiftRpm > 0.0 && shiftThreshold > 1e-6) {
                (shiftRpm * speedMph / shiftThreshold).coerceIn(0.0, shiftRpm * 1.15)
            } else 0.0

            samples += TrackTelemetrySample(
                distanceMeters = point.distanceMeters,
                elapsedSeconds = elapsed,
                speedKmh = speeds[index] * 3.6,
                throttleFraction = throttle,
                brakeFraction = brake,
                longitudinalG = (longitudinalAcceleration / 9.80665).coerceIn(-8.0, 8.0),
                lateralG = lateralG.coerceIn(-8.0, 8.0),
                gear = gear,
                rpm = rpm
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

    /**
     * Deterministic parameter search. Each candidate is a complete closed-lap
     * simulation; the fastest candidate which respects the combined grip
     * envelope is retained. This uses no learned model or random policy.
     */
    fun optimiseLap(
        path: TrackRoutePath,
        accelerationProfile: List<Pair<Double, Double>>,
        brakingDistanceFeet: Double,
        gripG: Double,
        speedLimitFraction: Double = 1.0,
        gearShiftSpeedsMph: List<Double> = emptyList(),
        shiftRpm: Double = 0.0,
        attempts: Int = 16
    ): TrackLapOptimisation? {
        if (attempts < 2 || !gripG.isFinite() || gripG <= 0.0) return null
        var bestLap: TrackTelemetryLap? = null
        var bestUtilization = 0.0
        for (index in 0 until attempts) {
            val utilization = 0.70 + 0.30 * index.toDouble() / (attempts - 1).toDouble()
            val candidate = simulateLap(
                path = path,
                accelerationProfile = accelerationProfile,
                brakingDistanceFeet = brakingDistanceFeet,
                speedLimitFraction = speedLimitFraction,
                gripG = gripG,
                gearShiftSpeedsMph = gearShiftSpeedsMph,
                shiftRpm = shiftRpm,
                corneringUtilization = utilization
            ) ?: continue
            val insideGripEnvelope = candidate.samples.all { sample ->
                hypot(sample.longitudinalG, sample.lateralG) <= gripG + 0.04
            }
            if (!insideGripEnvelope) continue
            if (bestLap == null || candidate.totalSeconds < bestLap.totalSeconds) {
                bestLap = candidate
                bestUtilization = utilization
            }
        }
        val selected = bestLap ?: return null
        return TrackLapOptimisation(selected, bestUtilization, attempts)
    }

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
