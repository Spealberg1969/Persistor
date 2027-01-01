package com.persistor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentScannerTest {
    @Test
    fun qualitySearchChoosesHighestQualityWithinByteTarget() {
        val visited = mutableListOf<Int>()
        val result = JpegByteTargetSearch.choose(targetBytes = 750, iterations = 7) { quality ->
            visited += quality
            ByteArray(quality * 10)
        }

        assertTrue(result.targetReached)
        assertEquals(75, result.quality)
        assertEquals(750, result.bytes.size)
        assertTrue(visited.size <= 7)
    }

    @Test
    fun qualitySearchReturnsImmediatelyWhenMaximumQualityFits() {
        val visited = mutableListOf<Int>()
        val result = JpegByteTargetSearch.choose(targetBytes = 1000) { quality ->
            visited += quality
            ByteArray(quality * 10)
        }

        assertEquals(95, result.quality)
        assertTrue(result.targetReached)
        assertEquals(listOf(95, 45), visited)
        assertEquals(450, result.minQualityBytes.size)
    }

    @Test
    fun qualitySearchReportsWhenEvenMinimumQualityExceedsTarget() {
        val result = JpegByteTargetSearch.choose(targetBytes = 100, iterations = 7) { quality ->
            ByteArray(quality * 10)
        }

        assertFalse(result.targetReached)
        assertEquals(45, result.quality)
        assertEquals(450, result.bytes.size)
        assertEquals(450, result.minQualityBytes.size)
    }

    @Test
    fun captureProfileSelectsSmallestAdequateFourByThreeCameraSize() {
        val selected = DocumentCaptureProfile.STANDARD.selectCaptureSize(
            listOf(
                DocumentCaptureSize(1600, 1200),
                DocumentCaptureSize(2560, 1440),
                DocumentCaptureSize(2688, 2016),
                DocumentCaptureSize(4000, 3000),
            ),
        )

        assertEquals(DocumentCaptureSize(2688, 2016), selected)
    }

    @Test
    fun paperCleanupKeepsScreenProfileCaptureAtOrAbove2400PixelsWhenAvailable() {
        val sizes = listOf(
            DocumentCaptureSize(1600, 1200),
            DocumentCaptureSize(1920, 1440),
            DocumentCaptureSize(2400, 1800),
            DocumentCaptureSize(2688, 2016),
        )

        assertEquals(
            DocumentCaptureSize(2400, 1800),
            DocumentCaptureProfile.SCREEN.selectCaptureSize(sizes, paperCleanupEnabled = true),
        )
        assertEquals(
            DocumentCaptureSize(1600, 1200),
            DocumentCaptureProfile.SCREEN.selectCaptureSize(sizes, paperCleanupEnabled = false),
        )
    }

    @Test
    fun captureProfileFallsBackToLargestAvailableCameraSize() {
        val selected = DocumentCaptureProfile.PRINT.selectCaptureSize(
            listOf(DocumentCaptureSize(1280, 720), DocumentCaptureSize(1920, 1080)),
        )

        assertEquals(DocumentCaptureSize(1920, 1080), selected)
    }

    @Test
    fun blackAndWhiteUsesLargestAvailableCameraResolution() {
        val selected = maximumAvailableCaptureSize(
            listOf(
                DocumentCaptureSize(0, 8000),
                DocumentCaptureSize(3840, 2160),
                DocumentCaptureSize(4000, 1000),
            ),
        )

        assertEquals(DocumentCaptureSize(3840, 2160), selected)
    }

    @Test
    fun blackAndWhiteLongEdgeLimitSupportsCompactAndPrintProfiles() {
        assertEquals(1200, BwPdfResolutionProfile.SCREEN.maxLongEdge)
        assertEquals(1800, BwPdfResolutionProfile.STANDARD.maxLongEdge)
        assertEquals(2400, BwPdfResolutionProfile.PRINT.maxLongEdge)
        assertEquals(2200, bwPdfLongEdgeLimit(2200))
        assertEquals(2400, bwPdfLongEdgeLimit(2600))
        assertEquals(1800, bwPdfLongEdgeLimit(1800))
        assertEquals(1200, bwPdfLongEdgeLimit(900))
        assertEquals(BwPdfResolutionProfile.STANDARD, BwPdfResolutionProfile.fromKey("unknown"))
        assertEquals(PdfStyleMode.BW_G4, PdfStyleMode.fromKey("color_mozjpeg"))
    }

    @Test
    fun portraitDefaultIsCenteredA4WithViewportMargins() {
        val frame = defaultDocumentFrame(400, 800)
        val viewportAspect = 400f / 800f
        val pixelAspect = frame.width * 400f / (frame.height * 800f)

        assertEquals(0.5f, frame.centerX, 0.0001f)
        assertEquals(0.5f, frame.centerY, 0.0001f)
        assertEquals(0.84f, frame.width, 0.0001f)
        assertEquals(210f / 297f, pixelAspect, 0.001f)
        assertTrue(frame.left >= 0.079f && frame.right <= 0.921f)
        assertTrue(viewportAspect < 1f)
    }

    @Test
    fun landscapeDefaultUsesLandscapeA4AndFitsWithinMargins() {
        val frame = defaultDocumentFrame(800, 400)
        val pixelAspect = frame.width * 800f / (frame.height * 400f)

        assertEquals(0.5f, frame.centerX, 0.0001f)
        assertEquals(0.5f, frame.centerY, 0.0001f)
        assertEquals(0.84f, frame.height, 0.0001f)
        assertEquals(297f / 210f, pixelAspect, 0.001f)
        assertTrue(frame.left >= 0.08f && frame.right <= 0.92f)
    }

    @Test
    fun portraitFrameTurnsIntoLandscapeWhenViewportRotates() {
        val portrait = defaultDocumentFrame(400, 800)
        val landscape = reflowDocumentFrameForViewport(portrait, previousViewportAspect = 0.5f, newViewportAspect = 2f)
        val physicalAspect = landscape.width * 2f / landscape.height

        assertEquals(0.5f, landscape.centerX, 0.0001f)
        assertEquals(0.5f, landscape.centerY, 0.0001f)
        assertEquals(portrait.width * portrait.height, landscape.width * landscape.height, 0.0001f)
        assertEquals(297f / 210f, physicalAspect, 0.001f)
    }

    @Test
    fun landscapeFrameTurnsIntoPortraitWhenViewportRotatesBack() {
        val landscape = defaultDocumentFrame(800, 400)
        val portrait = reflowDocumentFrameForViewport(landscape, previousViewportAspect = 2f, newViewportAspect = 0.5f)
        val physicalAspect = portrait.width * 0.5f / portrait.height

        assertEquals(0.5f, portrait.centerX, 0.0001f)
        assertEquals(0.5f, portrait.centerY, 0.0001f)
        assertEquals(landscape.width * landscape.height, portrait.width * portrait.height, 0.0001f)
        assertEquals(210f / 297f, physicalAspect, 0.001f)
    }

    @Test
    fun framePreservesPhysicalOrientationWhenViewportResizesWithoutRotating() {
        val initial = defaultDocumentFrame(400, 800)
        val resized = reflowDocumentFrameForViewport(initial, previousViewportAspect = 0.5f, newViewportAspect = 0.6f)

        assertEquals(initial.width * 0.5f / initial.height, resized.width * 0.6f / resized.height, 0.001f)
    }

    @Test
    fun lowerRightDragResizesUniformlyAboutFrameCenter() {
        val initial = DocumentFrame(0.2f, 0.2f, 0.8f, 0.8f)
        val resized = resizeDocumentFrameFromLowerRight(initial, pointerX = 0.95f, pointerY = 0.95f)

        assertEquals(0.05f, resized.left, 0.0001f)
        assertEquals(0.05f, resized.top, 0.0001f)
        assertEquals(0.95f, resized.right, 0.0001f)
        assertEquals(0.95f, resized.bottom, 0.0001f)
        assertEquals(initial.centerX, resized.centerX, 0.0001f)
        assertEquals(initial.centerY, resized.centerY, 0.0001f)
        assertEquals(initial.width / initial.height, resized.width / resized.height, 0.0001f)
    }

    @Test
    fun lowerRightDragClampsAtViewportBoundsAndMinimumSize() {
        val initial = DocumentFrame(0.2f, 0.2f, 0.8f, 0.8f)
        val expanded = resizeDocumentFrameFromLowerRight(initial, pointerX = 2f, pointerY = 2f)
        val shrunk = resizeDocumentFrameFromLowerRight(initial, pointerX = 0.5f, pointerY = 0.5f)

        assertTrue(expanded.left >= 0f && expanded.top >= 0f)
        assertTrue(expanded.right <= 1f && expanded.bottom <= 1f)
        assertEquals(0.5f, expanded.centerX, 0.0001f)
        assertTrue(shrunk.width >= MIN_DOCUMENT_FRAME_SIZE)
        assertTrue(shrunk.height >= MIN_DOCUMENT_FRAME_SIZE)
    }

    @Test
    fun bottomEdgeDragChangesOnlyHeightAndKeepsTopFixed() {
        val initial = DocumentFrame(0.2f, 0.15f, 0.8f, 0.75f)
        val resized = dragDocumentFrameBottom(initial, pointerY = 0.55f)
        val clampedSmall = dragDocumentFrameBottom(initial, pointerY = 0f)
        val clampedLarge = dragDocumentFrameBottom(initial, pointerY = 2f)

        assertEquals(initial.left, resized.left, 0f)
        assertEquals(initial.right, resized.right, 0f)
        assertEquals(initial.top, resized.top, 0f)
        assertEquals(0.55f, resized.bottom, 0f)
        assertEquals(initial.top + MIN_DOCUMENT_FRAME_SIZE, clampedSmall.bottom, 0.0001f)
        assertEquals(1f, clampedLarge.bottom, 0f)
    }

    @Test
    fun clampsArbitraryFrameIntoViewportAndMinimumBounds() {
        val clamped = clampDocumentFrame(DocumentFrame(-0.3f, 0.9f, 0.02f, 1.2f))

        assertEquals(0f, clamped.left, 0f)
        assertEquals(0.9f, clamped.top, 0f)
        assertEquals(MIN_DOCUMENT_FRAME_SIZE, clamped.width, 0.0001f)
        assertEquals(1f, clamped.bottom, 0f)
    }

    @Test
    fun centerFillMappingMapsNarrowViewportIntoWiderSource() {
        val viewport = DocumentFrame(0.2f, 0.1f, 0.8f, 0.9f)
        val mapped = mapViewportFrameToSource(viewport, sourceAspect = 2f, viewportAspect = 1f)

        assertEquals(0.35f, mapped.left, 0.0001f)
        assertEquals(0.65f, mapped.right, 0.0001f)
        assertEquals(viewport.top, mapped.top, 0.0001f)
        assertEquals(viewport.bottom, mapped.bottom, 0.0001f)
    }

    @Test
    fun centerFillMappingMapsShorterViewportIntoTallerSource() {
        val viewport = DocumentFrame(0.1f, 0.2f, 0.9f, 0.8f)
        val mapped = mapViewportFrameToSource(viewport, sourceAspect = 0.5f, viewportAspect = 1f)

        assertEquals(0.35f, mapped.top, 0.0001f)
        assertEquals(0.65f, mapped.bottom, 0.0001f)
        assertEquals(viewport.left, mapped.left, 0.0001f)
        assertEquals(viewport.right, mapped.right, 0.0001f)
    }

    @Test
    fun pixelCropBoundsAreAxisAlignedAndUseExclusiveEdges() {
        val crop = documentFrameToPixelRect(DocumentFrame(0.25f, 0.2f, 0.75f, 0.8f), 100, 200)

        assertEquals(DocumentPixelRect(25, 40, 75, 160), crop)
        assertEquals(50, crop.width)
        assertEquals(120, crop.height)
    }

    @Test
    fun pixelCropBoundsClampToSourceAndRemainNonempty() {
        val crop = documentFrameToPixelRect(DocumentFrame(0.999f, 0.999f, 1f, 1f), 100, 80)

        assertEquals(DocumentPixelRect(99, 79, 100, 80), crop)
        assertTrue(crop.width > 0 && crop.height > 0)
    }
}
