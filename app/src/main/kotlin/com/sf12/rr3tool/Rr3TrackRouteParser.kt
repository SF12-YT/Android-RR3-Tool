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
