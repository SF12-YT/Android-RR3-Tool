package com.sf12.rr3tool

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

    fun isSafeDepotRelativePath(path: String): Boolean {
        if (path.isBlank() || path.startsWith('/') || '\\' in path) return false
        return path.split('/').all { it.isNotBlank() && it != "." && it != ".." }
    }
}
