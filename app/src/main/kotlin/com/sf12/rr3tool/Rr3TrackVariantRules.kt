package com.sf12.rr3tool

import java.util.Locale

/**
 * Removes redundant lighting/time-of-day records while preserving genuinely
 * different circuit layouts (for example Monza GP and Monza Jr).
 */
internal object Rr3TrackVariantRules {
    fun <T> collapseTimeOfDayDuplicates(
        variants: List<T>,
        name: (T) -> String,
        folder: (T) -> String,
        time: (T) -> String,
        layout: (T) -> String
    ): List<T> {
        if (variants.size < 2) return variants

        val retained = variants.withIndex()
            .groupBy { indexed ->
                val item = indexed.value
                val baseName = Rr3EditorLogic.trackBaseName(
                    name(item), folder(item), time(item)
                )
                normalized(folder(item)) + "|" + normalized(baseName) + "|" + normalized(layout(item))
            }
            .values
            .mapNotNull { group ->
                group.minWithOrNull(
                    compareBy<IndexedValue<T>>(
                        { timePreference(time(it.value)) },
                        { normalized(time(it.value)) },
                        { it.index }
                    )
                )
            }

        // Keep the original layout ordering where possible; only the
        // redundant time-of-day siblings are removed.
        return retained.sortedBy { it.index }.map { it.value }
    }

    private fun timePreference(value: String): Int =
        when (value.trim().lowercase(Locale.ROOT)) {
            "day" -> 0
            "" -> 1
            else -> 2 + Rr3EditorLogic.trackTimeSortOrder(value)
        }

    private fun normalized(value: String): String =
        value.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
}
