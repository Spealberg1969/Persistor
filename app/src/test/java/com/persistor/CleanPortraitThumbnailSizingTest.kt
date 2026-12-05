package com.persistor

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanPortraitThumbnailSizingTest {
    @Test
    fun fillsLowerBlackSpaceToViewfinderWhileLeavingRoomForControls() {
        val bounds = cleanPortraitThumbnailBounds(360.dp, 800.dp, 0.75f)

        assertEquals(160f, bounds.width.value, 0.01f)
        assertEquals(226.2857f, bounds.height.value, 0.01f)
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

        assertEquals(CLEAN_CAMERA_CONTROL_BAR_HEIGHT.value, bounds.height.value, 0.01f)
        assertEquals(210f / 297f, bounds.width.value / bounds.height.value, 0.0001f)
    }

    @Test
    fun portraitPreviewRemainsInsideSafeBoundsAcrossCommonPhoneWidths() {
        val devices = listOf(
            320.dp to 640.dp,
            360.dp to 800.dp,
            393.dp to 873.dp,
            412.dp to 915.dp,
            480.dp to 960.dp,
        )

        devices.forEach { (width, height) ->
            val bounds = cleanPortraitThumbnailBounds(width, height, 0.75f)
            val safeWidth = (width - 200.dp).coerceAtLeast(0.dp)

            assertTrue("thumbnail width exceeds safe width on ${width.value}dp phone", bounds.width <= safeWidth)
            assertTrue("thumbnail height exceeds screen on ${width.value}dp phone", bounds.height <= height)
            if (bounds.width > 0.dp && bounds.height > 0.dp) {
                assertEquals(210f / 297f, bounds.width.value / bounds.height.value, 0.0001f)
            }
        }
    }

    @Test
    fun veryNarrowScreenKeepsCompactAccessibleLastShotBounds() {
        val bounds = cleanPortraitThumbnailBounds(180.dp, 800.dp, 0.75f)
        assertEquals(48.dp, bounds.width)
        assertEquals(67.8857f, bounds.height.value, 0.01f)
        assertEquals(210f / 297f, bounds.width.value / bounds.height.value, 0.0001f)
    }

    @Test
    fun portraitSettingsPanelsStayInsideWindowAndKeepAUsableShutterTarget() {
        listOf(160.dp, 240.dp, 360.dp, 640.dp, 800.dp).forEach { height ->
            val bounds = portraitSettingsLayoutBounds(height)

            assertTrue("panel bounds exceed ${height.value}dp window", bounds.topPanelHeight + bounds.bottomPanelHeight <= height)
            assertTrue("shutter target is too small at ${height.value}dp", bounds.shutterDiameter >= 48.dp)
            assertTrue("shutter target is too large at ${height.value}dp", bounds.shutterDiameter <= 104.dp)
        }
    }

    @Test
    fun splitScreenSettingsRetainRoomForFixedShutterFooter() {
        val bounds = portraitSettingsLayoutBounds(180.dp)
        val fixedFooterHeight = maxOf(bounds.shutterDiameter, 48.dp) + 8.dp

        assertTrue("fixed shutter footer must fit inside bottom panel", fixedFooterHeight <= bounds.bottomPanelHeight)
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

    @Test
    fun cleanPortraitControlsFitWithClearSpacingAndOrientationAlignedToShutter() {
        assertEquals(112.dp, CLEAN_CAMERA_SHUTTER_DIAMETER)
        assertEquals(12.dp, CLEAN_CAMERA_CONTROL_GAP)
        assertTrue(
            CLEAN_CAMERA_CONTROL_BAR_HEIGHT >=
                CLEAN_SETTINGS_TOUCH_TARGET + CLEAN_CAMERA_CONTROL_GAP + CLEAN_CAMERA_SHUTTER_DIAMETER,
        )
        assertEquals(
            32.dp,
            (CLEAN_CAMERA_SHUTTER_DIAMETER - CLEAN_ORIENTATION_LOCK_SIZE) / 2,
        )
    }

    @Test
    fun landscapeControlLayoutSpreadsButtonsAndAdaptsToNarrowRails() {
        val singleRow = cleanLandscapeControlsLayout(320.dp)
        assertEquals(CleanLandscapeControlsMode.SINGLE_ROW, singleRow.mode)
        assertEquals(CLEAN_CAMERA_SHUTTER_DIAMETER, singleRow.controlsHeight)

        val shutterRow = cleanLandscapeControlsLayout(172.dp)
        assertEquals(CleanLandscapeControlsMode.LOCK_AND_SHUTTER_ROW, shutterRow.mode)
        assertEquals(172.dp, shutterRow.controlsHeight)

        val stacked = cleanLandscapeControlsLayout(171.dp)
        assertEquals(CleanLandscapeControlsMode.VERTICAL_STACK, stacked.mode)
        assertEquals(232.dp, stacked.controlsHeight)
    }
}
