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


    /**
     * RR3 route assets may be stored raw or wrapped with container suffixes
     * such as .spline.bin.nct.
     */
    private fun routeAssetPayloadPath(relativePath: String): String {
        var path = relativePath.replace(92.toChar(), '/')
            .trim('/')
            .lowercase(java.util.Locale.ROOT)
        repeat(2) {
            path = when {
                path.endsWith(".nct") -> path.removeSuffix(".nct")
                path.endsWith(".bin") -> path.removeSuffix(".bin")
                else -> path
            }
        }
        return path
    }

    private fun routeAssetName(relativePath: String): String =
        routeAssetPayloadPath(relativePath).substringAfterLast('/')

    fun isTrackSplineAsset(relativePath: String): Boolean {
        if (!isTrackRouteAsset(relativePath)) return false
        val name = routeAssetName(relativePath)
        // Accept the normal named route files (for example spa.spline),
        // plus extensionless variants used by some other circuit folders.
        return name.endsWith(".spline") || name == "spline"
    }

    fun isTrackAiAsset(relativePath: String): Boolean {
        if (!isTrackRouteAsset(relativePath)) return false
        val name = routeAssetName(relativePath)
        return name.endsWith(".rr_ai") || name.endsWith(".ai") || name == "ai"
    }

    /** Returns the matching stem shared by a spline and its AI companion. */
    fun trackRouteAssetStem(relativePath: String): String? {
        if (!isTrackRouteAsset(relativePath)) return null
        val path = routeAssetPayloadPath(relativePath)
        val name = path.substringAfterLast('/')
        return when {
            name.endsWith(".spline") -> path.removeSuffix(".spline")
            name.endsWith(".rr_ai") -> path.removeSuffix(".rr_ai")
            name.endsWith(".ai") -> path.removeSuffix(".ai")
            name == "spline" || name == "ai" -> path.substringBeforeLast('/', "")
                .takeIf { it.isNotBlank() }
            else -> null
        }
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
