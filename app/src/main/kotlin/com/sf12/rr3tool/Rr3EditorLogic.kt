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

    fun matchesVehicleQuery(item: VehicleDonorSortKey<*>, rawQuery: String): Boolean {
        val tokens = rawQuery.trim().lowercase(Locale.ROOT).split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return true
        val fields = listOf(
            item.brand,
            vehicleYear(item.displayName)?.toString().orEmpty(),
            item.displayName,
            item.relativePath
        ).map { it.lowercase(Locale.ROOT) }
        return tokens.all { token -> fields.any { it.contains(token) } }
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
