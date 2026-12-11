package com.sf12.rr3tool

import java.util.Locale

/**
 * Resolves RR3's parallel gametext/text_en tables and provides a readable
 * fallback for identifiers that are absent from the installed language pack.
 */
internal object Rr3Localization {
    private fun clean(value: String): String =
        value.removePrefix("\uFEFF").trim().trim('\u0000').trim()

    private fun normalizedKey(value: String): String =
        clean(value).uppercase(Locale.ROOT)

    private fun looksLikeKey(value: String): Boolean =
        value.matches(Regex("[A-Za-z0-9_]+"))

    private fun cleanDisplay(value: String): String =
        clean(value).replace("\u0000", "").trim()

    fun buildEnglishLookup(keys: List<String>, values: List<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val keyRows = keys.map(::clean)
        val valueRows = values.map(::cleanDisplay)

        // Some RR3 language files store key/value pairs directly on each line.
        keyRows.forEach { row ->
            val separator = listOf('\t', '=').map { row.indexOf(it) }
                .filter { it > 0 }.minOrNull() ?: -1
            if (separator > 0) {
                val key = row.substring(0, separator).trim()
                val value = row.substring(separator + 1).trim()
                if (looksLikeKey(key) && value.isNotBlank()) result[normalizedKey(key)] = value
            }
        }

        // RR3 normally stores gametext and text_en as parallel line tables.
        // Preserve empty rows: dropping them independently would misalign keys.
        val offsets = if (keyRows.size == valueRows.size) listOf(0) else listOf(0, -1, 1, -2, 2)
        var bestOffset = 0
        var bestScore = -1
        for (offset in offsets) {
            var score = 0
            keyRows.indices.forEach { keyIndex ->
                val valueIndex = keyIndex + offset
                if (valueIndex in valueRows.indices &&
                    looksLikeKey(keyRows[keyIndex]) &&
                    valueRows[valueIndex].isNotBlank() &&
                    !looksLikeKey(valueRows[valueIndex])
                ) score++
            }
            if (score > bestScore) {
                bestScore = score
                bestOffset = offset
            }
        }
        keyRows.indices.forEach { keyIndex ->
            val key = keyRows[keyIndex]
            val valueIndex = keyIndex + bestOffset
            if (!looksLikeKey(key) || valueIndex !in valueRows.indices) return@forEach
            val value = valueRows[valueIndex]
            if (value.isNotBlank() && !looksLikeKey(value)) {
                result.putIfAbsent(normalizedKey(key), value)
            }
        }
        return result
    }

    fun resolve(key: String, lookup: Map<String, String>): String? {
        val normalized = normalizedKey(key)
        if (normalized.isBlank()) return null
        return lookup[normalized]
            ?: lookup.entries.firstOrNull { it.key.equals(normalized, ignoreCase = true) }?.value
            ?: lookup[key.trim()]?.takeIf { it.isNotBlank() }
    }

    fun fallbackName(rawKey: String): String {
        val key = normalizedKey(rawKey)
        if (key.isBlank()) return "Unnamed RR3 item"
        when (key) {
            "SERIES_TITLE_PORCHE50" -> return "Porsche 50"
        }
        val displayKey = key
            .replace(Regex("_(?:NODE|CUSTOM)_\\d+(?:_FIELD_\\d+)?(?:_\\d+)?$"), "")
            .let { if (it.startsWith("SERIES_TITLE_")) it.replace(Regex("_\\d+$"), "") else it }
        var readable = displayKey
            .replace(Regex("^(STREAM_|SERIES_TITLE_|EVENT_TITLE_|TITLE_)"), "")
            .replace(Regex("(_TITLE|_NAME|_DESCRIPTION)$"), "")
            .replace('_', ' ')
            .trim()
            .lowercase(Locale.ROOT)
        if (readable.isBlank()) readable = key.replace('_', ' ').lowercase(Locale.ROOT)
        val minorWords = setOf("a", "an", "and", "as", "at", "but", "by", "for", "in", "of", "on", "or", "the", "to")
        return readable.split(Regex("\\s+")).mapIndexed { index, word ->
            if (index > 0 && word in minorWords) word else word.replaceFirstChar { it.titlecase(Locale.ROOT) }
        }.joinToString(" ")
    }
}
