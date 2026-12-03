package com.persistor

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanPortraitThumbnailSizingTest {
    @Test
    fun fillsLowerBlackSpaceToViewfinderWhileLeavingRoomForControls() {
        val bounds = cleanPortraitThumbnailBounds(360.dp, 800.dp, 0.75f)

        assertEquals(159.798f, bounds.width.value, 0.01f)
        assertEquals(226f, bounds.height.value, 0.01f)
        assertEquals(210f / 297f, bounds.width.value / bounds.height.value, 0.0001f)
    }

    @Test
    fun compactScreenKeepsThumbnailWithinAvailableControlWidth() {
        val bounds = cleanPortraitThumbnailBounds(320.dp, 800.dp, 0.75f)

        assertEquals(120.dp, bounds.width)
        assertEquals(169.7143f, bounds.height.value, 0.01f)
    }

    @Test
    fun thumbnailStopsAtViewfinderWhenThereIsNoLetterboxSpaceBelowIt() {
        val bounds = cleanPortraitThumbnailBounds(360.dp, 600.dp, 0.75f)

        assertEquals(132.dp, bounds.height)
        assertEquals(210f / 297f, bounds.width.value / bounds.height.value, 0.0001f)
    }

    @Test
    fun veryNarrowScreenNeverProducesNegativeThumbnailWidth() {
        val bounds = cleanPortraitThumbnailBounds(180.dp, 800.dp, 0.75f)
        assertEquals(0.dp, bounds.width)
        assertEquals(0.dp, bounds.height)
    }

    @Test
    fun landscapePreviewFitsA4LandscapeWithoutExceedingEitherBoundary() {
        val bounds = fitA4ThumbnailBounds(400.dp, 300.dp, landscape = true)

        assertEquals(400.dp, bounds.width)
        assertEquals(297f / 210f, bounds.width.value / bounds.height.value, 0.0001f)
        assertTrue(bounds.height <= 300.dp)
        assertEquals(landscapeCameraRailWidth(800.dp), 304.dp)
        assertEquals(landscapeCameraRailWidth(600.dp), 280.dp)
        assertEquals(landscapeCameraRailWidth(400.dp), 220.dp)
        assertEquals(180.dp, 400.dp - landscapeCameraRailWidth(400.dp))
    }
}
