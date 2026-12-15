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

        fun isCota(item: T): Boolean {
            val rawIdentity = listOf(name(item), folder(item)).joinToString(" ")
            return normalized(rawIdentity).contains("circuitoftheamericas") ||
                Regex("(^|[^a-z])cota([^a-z]|$)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(rawIdentity)
        }
        fun layoutKey(item: T): String {
            val explicit = normalized(layout(item))
            if (explicit.isNotBlank()) return explicit
            if (!isCota(item)) return ""
            val base = normalized(Rr3EditorLogic.trackBaseName(name(item), folder(item), time(item)))
            return when {
                base.endsWith("grandprix") || base.endsWith("gp") -> "gp"
                base.endsWith("club") -> "club"
                else -> ""
            }
        }
        val retained = variants.withIndex()
            .groupBy { indexed ->
                val item = indexed.value
                val baseName = Rr3EditorLogic.trackBaseName(
                    name(item), folder(item), time(item)
                )
                val circuit = if (isCota(item)) "circuitoftheamericas"
                    else normalized(folder(item)) + "|" + normalized(baseName)
                circuit + "|" + layoutKey(item)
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

        // groupBy preserves the first-seen layout order. Do not sort by the
        // selected time variant's index: that can reorder layouts when a later
        // preferred-time record wins over an earlier night/dusk record.
        return retained.map { it.value }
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
