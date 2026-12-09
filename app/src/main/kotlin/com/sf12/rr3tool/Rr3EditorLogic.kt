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

    fun formatCareerTierName(name: String, displayTemplate: String, tierIndex: Int): String {
        val ordinal = (tierIndex + 1).coerceAtLeast(1)
        val expanded = displayTemplate.trim()
            .replace(Regex("""(?i)\[\s*tier[_ -]?num[^\]]*\]"""), ordinal.toString())
            .replace(Regex("\\s+"), " ")
            .trim()
        val primary = name.trim().replace(Regex("\\s+"), " ")
        return when {
            primary.isBlank() -> expanded
            expanded.isBlank() || expanded.equals(primary, ignoreCase = true) -> primary
            else -> "$primary • $expanded"
        }
    }

    fun trackBaseName(name: String, folder: String, time: String): String {
        val folderName = folder.replace('\\', '/').substringAfterLast('/').replace('_', ' ').trim()
        var result = name.trim().ifBlank {
            folderName.split(Regex("\\s+")).filter { it.isNotBlank() }
                .joinToString(" ") { part -> part.replaceFirstChar { it.titlecase(Locale.ROOT) } }
        }
        val variant = time.trim()
        if (variant.isNotBlank()) {
            val escaped = Regex.escape(variant)
            result = result
                .replace(Regex("(?i)\\s*\\(\\s*$escaped\\s*\\)\\s*$"), "")
                .replace(Regex("(?i)\\s+$escaped\\s*$"), "")
        }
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
