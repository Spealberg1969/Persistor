package com.persistor

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class CleanPortraitThumbnailSizingTest {
    @Test
    fun fillsLowerBlackSpaceToViewfinderWhileLeavingRoomForControls() {
        val bounds = cleanPortraitThumbnailBounds(360.dp, 800.dp, 0.75f)

        assertEquals(160.dp, bounds.width)
        assertEquals(226.dp, bounds.height)
    }

    @Test
    fun compactScreenKeepsThumbnailWithinAvailableControlWidth() {
        val bounds = cleanPortraitThumbnailBounds(320.dp, 800.dp, 0.75f)

        assertEquals(120.dp, bounds.width)
        assertEquals(252.6667f, bounds.height.value, 0.01f)
    }

    @Test
    fun thumbnailStopsAtViewfinderWhenThereIsNoLetterboxSpaceBelowIt() {
        val bounds = cleanPortraitThumbnailBounds(360.dp, 600.dp, 0.75f)

        assertEquals(160.dp, bounds.width)
        assertEquals(132.dp, bounds.height)
    }

    @Test
    fun veryNarrowScreenNeverProducesNegativeThumbnailWidth() {
        assertEquals(0.dp, cleanPortraitThumbnailBounds(180.dp, 800.dp, 0.75f).width)
    }
}
