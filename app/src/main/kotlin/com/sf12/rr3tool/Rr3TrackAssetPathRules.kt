package com.sf12.rr3tool

/**
 * Keeps track-route discovery inside individual RR3 track folders. Shared
 * Tracks/data and Tracks/common assets are not circuit folders, and Resource
 * and Processed trees contain generated/support data rather than route paths.
 */
internal object Rr3TrackAssetPathRules {
    /** Track catalogue records live in Tracks/data, not inside a circuit folder. */
    fun isTrackDataCatalogAsset(relativePath: String): Boolean {
        val parts = relativePath.replace(92.toChar(), '/')
            .split('/')
            .filter { it.isNotBlank() }
            .map { it.lowercase(java.util.Locale.ROOT) }
        val tracksIndex = parts.indexOfLast { it == "tracks" }
        if (tracksIndex < 0 || tracksIndex != parts.lastIndex - 2) return false
        if (tracksIndex != 0 && parts[tracksIndex - 1] != ".depot") return false
        return parts[tracksIndex + 1] == "data" &&
            parts.last().endsWith(".bin.nct")
    }

    fun isTrackRouteAsset(relativePath: String): Boolean {
        val parts = relativePath.replace(92.toChar(), '/')
            .split('/')
            .filter { it.isNotBlank() }
            .map { it.lowercase(java.util.Locale.ROOT) }

        val tracksIndex = parts.indexOfLast { it == "tracks" }
        if (tracksIndex < 0 || parts.size <= tracksIndex + 2) return false

        // Indexed depot paths normally start at Tracks/. Also accept an
        // explicitly rooted .depot/Tracks path, but not unrelated folders
        // which merely happen to contain a directory called Tracks.
        if (tracksIndex != 0 && parts[tracksIndex - 1] != ".depot") return false

        val trackFolder = parts[tracksIndex + 1]
        if (trackFolder == "data" || trackFolder == "common") return false

        val ignoredFolders = setOf("resource", "resources", "processed")
        return parts.drop(tracksIndex + 2).none { it in ignoredFolders }
    }
}
