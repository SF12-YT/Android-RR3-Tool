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
        // A final newline is a file terminator, not a translatable row.
        // Normalize trailing blank rows only; never shift rows inside a table.
        val keyRows = keys.map(::clean).dropLastWhile { it.isBlank() }
        val valueRows = values.map(::cleanDisplay).dropLastWhile { it.isBlank() }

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

        // RR3 stores gametext and text_en as parallel line tables. Never
        // guess a +/- row offset when their lengths differ: that can return a
        // plausible translation belonging to a completely different key.
        // The stock 14.x F1 hub block has several stable anchor rows. When all
        // anchors match, expose only the official GAMETEXT_F1_HUB_* family;
        // custom keys and all unrelated rows remain unresolved until the
        // language tables are brought back into alignment.
        if (keyRows.size != valueRows.size) {
            val stockF1Anchors = listOf(
                "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_TITLE" to "2024 SEASON",
                "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_CARD_BLURB" to "Take on the 2024 Season of Formula 1®",
                "GAMETEXT_F1_HUB_2024_SEASON_CARD_TITLE" to "GRAND PRIX™\\nSPECIAL EVENTS",
                "GAMETEXT_F1_HUB_2024_SEASON_CARD_BLURB" to "Prove your skills in these exciting F1® events!",
                "GAMETEXT_F1_HUB_2024_SEASON_SCREEN_NAME" to "Grand Prix™ Special Events",
                "GAMETEXT_F1_HUB_2024_PREVIOUS_GROUP_SERIES_LOCKED_OWNED" to "PLACEHOLDER UNLOCK REQUIREMENTS"
            )
            val verifiedF1Rows = stockF1Anchors.all { (key, expected) ->
                val index = keyRows.indexOf(key)
                index >= 0 && valueRows.getOrNull(index) == expected
            }
            val generatedKeyPrefixes = listOf(
                "GAMETEXT_RR3_CUSTOM_HUB_",
                "GAMETEXT_RR3_CUSTOM_SEASON_CARD_",
                "GAMETEXT_RR3_CUSTOM_GROUP_FLAVOUR_",
                "GAMETEXT_STREAM_GROUP_RR3_CUSTOM_",
                "GAMETEXT_STREAM_GROUP_CUSTOM_",
                "GAMETEXT_SERIES_TITLE_",
                "GAMETEXT_SERIES_DESC_"
            )
            val safeCount = minOf(keyRows.size, valueRows.size)
            for (index in 0 until safeCount) {
                val key = keyRows[index]
                val value = valueRows[index]
                val verifiedStockKey =
                    verifiedF1Rows && key.startsWith("GAMETEXT_F1_HUB_")
                // These prefixes are emitted only by the RR3 Tool writer.
                // Its append operation pads shorter language files before
                // inserting each new translation at the matching key row.
                val generatedByThisWriter =
                    generatedKeyPrefixes.any { prefix -> key.startsWith(prefix) }
                if ((verifiedStockKey || generatedByThisWriter) &&
                    value.isNotBlank() && !looksLikeKey(value)) {
                    result.putIfAbsent(normalizedKey(key), value)
                }
            }
            return result
        }

        keyRows.indices.forEach { index ->
            val key = keyRows[index]
            val value = valueRows[index]
            if (!looksLikeKey(key) || value.isBlank() || looksLikeKey(value)) return@forEach
            result.putIfAbsent(normalizedKey(key), value)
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
        val displayKey = when {
            key.startsWith("STREAM_GROUP_RR3_CUSTOM_") ->
                key.removePrefix("STREAM_GROUP_RR3_CUSTOM_")
            key.startsWith("STREAM_GROUP_CUSTOM_") ->
                key.removePrefix("STREAM_GROUP_CUSTOM_")
            else -> key
        }.replace(Regex("_(?:NODE|CUSTOM)_\\d+(?:_FIELD_\\d+)?(?:_\\d+)?$"), "")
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
