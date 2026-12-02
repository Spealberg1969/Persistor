package com.persistor

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class CleanPortraitThumbnailSizingTest {
    @Test
    fun wideScreenUsesFullControlBarHeightAsThumbnailSize() {
        assertEquals(132.dp, cleanPortraitThumbnailSize(360.dp))
    }

    @Test
    fun compactScreenShrinksThumbnailToKeepRoomForControls() {
        assertEquals(128.dp, cleanPortraitThumbnailSize(320.dp))
    }

    @Test
    fun veryNarrowScreenNeverProducesNegativeThumbnailWidth() {
        assertEquals(0.dp, cleanPortraitThumbnailSize(180.dp))
    }
}
