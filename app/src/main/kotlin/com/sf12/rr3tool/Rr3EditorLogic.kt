package com.sf12.rr3tool

import java.security.MessageDigest
import java.util.Locale

internal data class VehicleDonorSortKey<T>(
    val value: T,
    val brand: String,
    val displayName: String,
    val relativePath: String = ""
)

internal object Rr3EditorLogic {
    private val yearPattern = Regex("""\b(?:19|20)\d{2}\b""")

    fun vehicleYear(displayName: String): Int? =
        yearPattern.find(displayName)?.value?.toIntOrNull()

    fun <T> sortVehicleDonors(items: List<VehicleDonorSortKey<T>>): List<VehicleDonorSortKey<T>> =
        items.sortedWith(
            compareBy<VehicleDonorSortKey<T>>(
                { it.brand.ifBlank { "Other" }.lowercase(Locale.ROOT) },
                { vehicleYear(it.displayName) ?: Int.MAX_VALUE },
                { it.displayName.lowercase(Locale.ROOT) },
                { it.relativePath.lowercase(Locale.ROOT) }
            )
        )

    fun matchesTextQuery(fields: Iterable<String>, rawQuery: String): Boolean {
        val tokens = rawQuery.trim().lowercase(Locale.ROOT).split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return true
        val normalizedFields = fields.map { it.lowercase(Locale.ROOT) }.toList()
        return tokens.all { token -> normalizedFields.any { it.contains(token) } }
    }

    fun matchesVehicleQuery(item: VehicleDonorSortKey<*>, rawQuery: String): Boolean =
        matchesTextQuery(
            listOf(
                item.brand,
                vehicleYear(item.displayName)?.toString().orEmpty(),
                item.displayName,
                item.relativePath
            ),
            rawQuery
        )

    fun cleanCareerMenuLabel(raw: String, kind: String = "auto"): String {
        var value = raw.trim().replace(Regex("\\s+"), " ")
        if (value.isBlank()) return ""
        val normalizedKind = kind.lowercase(Locale.ROOT)
        if (normalizedKind == "class" || normalizedKind == "auto") {
            value = value.replace(
                Regex("""(?i)^(?:group|class)(?:\s+name(?:\s+numbered)?)?\s*[:：\-–—•·]?\s*"""),
                ""
            )
        }
        if (normalizedKind == "variant" || normalizedKind == "season" || normalizedKind == "auto") {
            value = value.replace(
                Regex("""(?i)^(?:(?:season|variant)(?:\s*/\s*(?:season|variant))?)\s+(?:name(?:\s+numbered)?|numbered)\b\s*[:：\-–—•·]?\s*"""),
                ""
            )
            value = value.replace(
                Regex("""(?i)^(?:season\s*/\s*variant|season|variant)\s+"""),
                ""
            )
        }
        return value.trim().trimStart('•', '·', ':', '-', '–', '—').trim()
    }

    fun formatCareerTierName(name: String, displayTemplate: String, tierIndex: Int): String {
        val ordinal = (tierIndex + 1).coerceAtLeast(1)
        fun expand(raw: String): String = raw.trim()
            // Some RR3 text entries are truncated before the closing bracket.
            .replace(Regex("""(?i)\[\s*tier[_ -]?num[^\]]*(?:\]|$)"""), ordinal.toString())
            .replace(Regex("""(?i)\btier[_ -]?num(?:ber)?\b(?:\.{2,3})?"""), ordinal.toString())
            .replace(Regex("\\s+"), " ")
            .trim()
        val primary = expand(name)
            .replace(Regex("""(?i)^tier[\s_-]*name(?:\s+numbered)?\s*(?:[•·:–—-]\s*)?"""), "")
            .trim()
        val template = expand(displayTemplate)
            .replace(Regex("""(?i)^tier[\s_-]*name(?:\s+numbered)?\s*(?:[•·:–—-]\s*)?"""), "")
            .trim()
        return when {
            template.isNotBlank() && primary.isBlank() -> template
            primary.isNotBlank() && template.isBlank() -> primary
            primary.isNotBlank() && template.equals(primary, ignoreCase = true) -> primary
            primary.isNotBlank() && template.isNotBlank() -> "$primary • $template"
            else -> "Tier $ordinal"
        }
    }

    fun comparisonScorePercent(value: Double, other: Double, higherIsBetter: Boolean): Double? {
        if (!value.isFinite() || !other.isFinite() || value < 0.0 || other < 0.0) return null
        if (kotlin.math.abs(value - other) < 1e-9) return 100.0
        return if (higherIsBetter) {
            val best = maxOf(value, other)
            if (best == 0.0) 100.0 else (value / best * 100.0).coerceIn(0.0, 100.0)
        } else {
            val best = minOf(value, other)
            if (value == 0.0) 100.0
            else if (best == 0.0) 0.0
            else (best / value * 100.0).coerceIn(0.0, 100.0)
        }
    }

    /**
     * Builds an estimated speed/time profile from RR3's stored 0–60 time,
     * power, weight and grip. A simple longitudinal model is calibrated to
     * the game's 0–60 figure, then extended to the stored top speed.
     * Returned points are (elapsed seconds, speed mph).
     */
    fun longitudinalSpeedProfile(
        weightLb: Double,
        powerHp: Double,
        gripG: Double,
        zeroToSixtySeconds: Double,
        topSpeedMph: Double
    ): List<Pair<Double, Double>>? {
        if (!weightLb.isFinite() || weightLb <= 0.0 ||
            !powerHp.isFinite() || powerHp <= 0.0 ||
            !gripG.isFinite() || gripG <= 0.0 ||
            !zeroToSixtySeconds.isFinite() || zeroToSixtySeconds <= 0.0 ||
            !topSpeedMph.isFinite() || topSpeedMph < 60.0
        ) return null

        val massSlugs = weightLb / 32.174
        val tractionAcceleration = gripG * 32.174
        val enginePowerFtLbPerSecond = powerHp * 550.0 * 0.86
        val mphToFeetPerSecond = 5280.0 / 3600.0

        fun integrate(scale: Double, limitMph: Double, stepMph: Double): List<Pair<Double, Double>> {
            val points = ArrayList<Pair<Double, Double>>()
            var speed = 0.0
            var time = 0.0
            points += time to speed
            while (speed < limitMph - 1e-9) {
                val nextSpeed = minOf(limitMph, speed + stepMph)
                val midpointFps = ((speed + nextSpeed) * 0.5) * mphToFeetPerSecond
                val tractionLimited = tractionAcceleration
                val powerLimited = enginePowerFtLbPerSecond /
                    (massSlugs * midpointFps.coerceAtLeast(2.0))
                val acceleration = minOf(tractionLimited, powerLimited) * scale
                if (!acceleration.isFinite() || acceleration <= 1e-6) return emptyList()
                val deltaSpeedFps = (nextSpeed - speed) * mphToFeetPerSecond
                time += deltaSpeedFps / acceleration
                speed = nextSpeed
                points += time to speed
            }
            return points
        }

        fun timeToSixty(scale: Double): Double {
            val profile = integrate(scale, 60.0, 0.25)
            return profile.lastOrNull()?.first ?: Double.POSITIVE_INFINITY
        }

        var low = 0.0001
        var high = 10000.0
        if (timeToSixty(low) < zeroToSixtySeconds ||
            timeToSixty(high) > zeroToSixtySeconds
        ) return null
        repeat(64) {
            val middle = (low + high) * 0.5
            if (timeToSixty(middle) > zeroToSixtySeconds) low = middle else high = middle
        }
        val calibratedScale = (low + high) * 0.5
        val profile = integrate(calibratedScale, topSpeedMph, 1.0)
        if (profile.size < 2) return null
        return profile
    }

    /**
     * Constant-deceleration stopping curve constrained by RR3's official
     * 60–0 braking distance. Returned points are (elapsed seconds, speed mph).
     */
    fun brakingSpeedProfile(
        brakingDistanceFeet: Double,
        initialSpeedMph: Double = 60.0,
        samples: Int = 60
    ): List<Pair<Double, Double>>? {
        if (!brakingDistanceFeet.isFinite() || brakingDistanceFeet <= 0.0 ||
            !initialSpeedMph.isFinite() || initialSpeedMph <= 0.0 || samples < 2
        ) return null
        val initialFps = initialSpeedMph * 5280.0 / 3600.0
        val deceleration = initialFps * initialFps / (2.0 * brakingDistanceFeet)
        if (!deceleration.isFinite() || deceleration <= 0.0) return null
        val stopTime = initialFps / deceleration
        return (0..samples).map { index ->
            val fraction = index.toDouble() / samples.toDouble()
            val speedFps = (initialFps - deceleration * stopTime * fraction).coerceAtLeast(0.0)
            (stopTime * fraction) to (speedFps * 3600.0 / 5280.0)
        }
    }

    data class LapTimeEstimate(
        val totalSeconds: Double,
        val accelerationSeconds: Double,
        val accelerationDistanceMeters: Double,
        val brakingSeconds: Double,
        val brakingDistanceMeters: Double,
        val cruiseSeconds: Double,
        val cruiseSpeedMph: Double
    )

    /**
     * An idealised lap integral: one acceleration phase from the selected
     * effective corner speed to the car's stored top speed, one braking phase
     * back to that speed, then a cruise phase for the remaining distance.
     * The acceleration distance is integrated from the calibrated v(t)
     * samples; the braking phase follows the stored 60–0 distance.
     */
    fun estimateLapTimeByIntegration(
        trackDistanceKm: Double,
        accelerationProfile: List<Pair<Double, Double>>,
        brakingDistanceFeet: Double,
        effectiveCornerSpeedFraction: Double
    ): LapTimeEstimate? {
        if (!trackDistanceKm.isFinite() || trackDistanceKm <= 0.0 ||
            !brakingDistanceFeet.isFinite() || brakingDistanceFeet <= 0.0 ||
            !effectiveCornerSpeedFraction.isFinite() ||
            effectiveCornerSpeedFraction !in 0.25..0.95 ||
            accelerationProfile.size < 2
        ) return null
        val topSpeedMph = accelerationProfile.last().second
        val cornerSpeedMph = topSpeedMph * effectiveCornerSpeedFraction
        if (topSpeedMph <= cornerSpeedMph || cornerSpeedMph <= 0.0) return null
        val cornerTime = timeAtSpeed(accelerationProfile, cornerSpeedMph) ?: return null
        val topTime = accelerationProfile.last().first
        val clipped = ArrayList<Pair<Double, Double>>()
        clipped += cornerTime to cornerSpeedMph
        accelerationProfile.filter { it.first > cornerTime + 1e-9 }.forEach(clipped::add)
        var accelerationDistanceMeters = 0.0
        for (i in 1 until clipped.size) {
            val previous = clipped[i - 1]
            val current = clipped[i]
            val deltaSeconds = current.first - previous.first
            if (deltaSeconds <= 0.0) continue
            val averageMps = ((previous.second + current.second) * 0.5) * 0.44704
            accelerationDistanceMeters += averageMps * deltaSeconds
        }
        val accelerationSeconds = (topTime - cornerTime).coerceAtLeast(0.0)

        val mphToFeetPerSecond = 5280.0 / 3600.0
        val speed60Fps = 60.0 * mphToFeetPerSecond
        val averageDeceleration = speed60Fps * speed60Fps / (2.0 * brakingDistanceFeet)
        val topSpeedFps = topSpeedMph * mphToFeetPerSecond
        val cornerSpeedFps = cornerSpeedMph * mphToFeetPerSecond
        val brakingSeconds = (topSpeedFps - cornerSpeedFps) / averageDeceleration
        val brakingDistanceMeters =
            (topSpeedFps * topSpeedFps - cornerSpeedFps * cornerSpeedFps) /
                (2.0 * averageDeceleration) * 0.3048
        val trackDistanceMeters = trackDistanceKm * 1000.0
        val cruiseDistance = trackDistanceMeters - accelerationDistanceMeters - brakingDistanceMeters
        if (!cruiseDistance.isFinite() || cruiseDistance <= 0.0 ||
            !brakingSeconds.isFinite() || brakingSeconds <= 0.0
        ) return null
        val cruiseSpeedMps = cornerSpeedFps * 0.3048
        val cruiseSeconds = cruiseDistance / cruiseSpeedMps
        val total = accelerationSeconds + brakingSeconds + cruiseSeconds
        if (!total.isFinite() || total <= 0.0) return null
        return LapTimeEstimate(
            total, accelerationSeconds, accelerationDistanceMeters,
            brakingSeconds, brakingDistanceMeters, cruiseSeconds, cornerSpeedMph
        )
    }

    fun timeAtSpeed(profile: List<Pair<Double, Double>>, requestedSpeedMph: Double): Double? {
        if (profile.size < 2 || !requestedSpeedMph.isFinite() || requestedSpeedMph < 0.0) return null
        if (requestedSpeedMph <= profile.first().second) return profile.first().first
        for (index in 1 until profile.size) {
            val previous = profile[index - 1]
            val current = profile[index]
            if (requestedSpeedMph <= current.second) {
                val span = current.second - previous.second
                if (span <= 0.0) return current.first
                val fraction = ((requestedSpeedMph - previous.second) / span).coerceIn(0.0, 1.0)
                return previous.first + (current.first - previous.first) * fraction
            }
        }
        return profile.last().first.takeIf { requestedSpeedMph <= profile.last().second + 1e-6 }
    }

    fun estimateLapSeconds(distanceKm: Double, maxSpeedMph: Double, averageSpeedFraction: Double): Double? {
        if (!distanceKm.isFinite() || distanceKm <= 0.0 ||
            !maxSpeedMph.isFinite() || maxSpeedMph <= 0.0 ||
            !averageSpeedFraction.isFinite() || averageSpeedFraction !in 0.1..0.95
        ) return null
        val averageSpeedKmh = maxSpeedMph * 1.609344 * averageSpeedFraction
        return distanceKm / averageSpeedKmh * 3600.0
    }

    fun trackBaseName(name: String, folder: String, time: String): String {
        val folderName = folder.replace('\\', '/').substringAfterLast('/').replace('_', ' ').trim()
        var result = name.trim().ifBlank {
            folderName.split(Regex("\\s+")).filter { it.isNotBlank() }
                .joinToString(" ") { part -> part.replaceFirstChar { it.titlecase(Locale.ROOT) } }
        }
        val timeTokens = (listOf(time) + listOf("afternoon", "morning", "sunset", "night", "dawn"))
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinctBy { it.lowercase(Locale.ROOT) }
            .sortedByDescending(String::length)
        var previous: String
        do {
            previous = result
            for (token in timeTokens) {
                val escaped = Regex.escape(token)
                result = result
                    .replace(Regex("(?i)\\s*\\(\\s*$escaped\\s*\\)\\s*$"), "")
                    .replace(Regex("(?i)[\\s_-]+$escaped\\s*$"), "")
            }
        } while (result != previous)
        return result.replace('_', ' ').replace(Regex("\\s+"), " ").trim()
    }

    fun trackTimeSortOrder(time: String): Int = when (time.trim().lowercase(Locale.ROOT)) {
        "", "day" -> 0
        "morning", "dawn" -> 1
        "noon" -> 2
        "afternoon" -> 3
        "evening" -> 4
        "sunset" -> 5
        "dusk" -> 6
        "night" -> 7
        else -> 50
    }

    fun formatTrackVariantName(baseName: String, time: String, layout: String, includeLayout: Boolean): String {
        val parts = mutableListOf(baseName.trim().ifBlank { "Unnamed track" })
        val variant = time.trim()
        if (variant.isNotBlank() && !variant.equals("Day", true) && !variant.equals("Noon", true)) {
            parts += variant
        }
        if (includeLayout && layout.isNotBlank()) parts += layout.trim()
        return parts.joinToString(" ")
    }

    fun speedAtGearChanges(
        topSpeedMph: Double,
        limiterRpm: Double,
        shiftRpm: Double,
        gearRatios: List<Double>
    ): List<Double>? {
        if (!topSpeedMph.isFinite() || topSpeedMph <= 0.0 ||
            !limiterRpm.isFinite() || limiterRpm <= 0.0 ||
            !shiftRpm.isFinite() || shiftRpm <= 0.0 ||
            gearRatios.isEmpty() || gearRatios.any { !it.isFinite() || it <= 0.0 }
        ) return null
        val topRatio = gearRatios.last()
        val shiftFraction = (shiftRpm / limiterRpm).coerceIn(0.01, 1.0)
        var previous = 0.0
        val speeds = gearRatios.mapIndexed { index, ratio ->
            val raw = if (index == gearRatios.lastIndex) topSpeedMph
                else topSpeedMph * topRatio / ratio * shiftFraction
            val speed = raw.coerceIn(previous, topSpeedMph)
            previous = speed
            speed
        }.toMutableList()
        speeds[speeds.lastIndex] = topSpeedMph
        return speeds
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(Locale.ROOT, it.toInt() and 0xff)
        }

    fun fingerprintMatches(expectedSha256: String, currentBytes: ByteArray): Boolean =
        expectedSha256.isNotBlank() &&
            expectedSha256.equals(sha256(currentBytes), ignoreCase = true)

    fun isSafeDepotRelativePath(path: String): Boolean {
        if (path.isBlank() || path.startsWith('/') || '\\' in path) return false
        return path.split('/').all { it.isNotBlank() && it != "." && it != ".." }
    }
}
