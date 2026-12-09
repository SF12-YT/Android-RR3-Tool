package com.sf12.rr3tool

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Rr3TrackAssetPathRulesTest {
    @Test
    fun acceptsAssetsInsideIndividualTrackFolders() {
        assertTrue(Rr3TrackAssetPathRules.isTrackRouteAsset("Tracks/Bathurst/ai_spline.spline"))
        assertTrue(Rr3TrackAssetPathRules.isTrackRouteAsset("Tracks/Spa/Layouts/GP/route.rr_ai.nct"))
        assertTrue(Rr3TrackAssetPathRules.isTrackRouteAsset(".depot/Tracks/Suzuka/ai_spline.spline"))
    }

    @Test
    fun excludesSharedFoldersAndGeneratedTrackSubfolders() {
        assertFalse(Rr3TrackAssetPathRules.isTrackRouteAsset("Tracks/data/bathurst.bin.nct"))
        assertFalse(Rr3TrackAssetPathRules.isTrackRouteAsset("Tracks/common/shared.spline"))
        assertFalse(Rr3TrackAssetPathRules.isTrackRouteAsset("Tracks/Bathurst/Resource/minimap.m3g"))
        assertFalse(Rr3TrackAssetPathRules.isTrackRouteAsset("Tracks/Bathurst/Processed/cache.spline"))
        assertFalse(Rr3TrackAssetPathRules.isTrackRouteAsset("Vehicles/Bathurst/ai_spline.spline"))
    }
}
