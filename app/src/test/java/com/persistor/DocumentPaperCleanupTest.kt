package com.persistor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentPaperCleanupTest {
    @Test
    fun usesConservativePaperThresholdAndChromaLimit() {
        assertEquals(232, DocumentPaperCleanup.PAPER_THRESHOLD)
        assertEquals(32, DocumentPaperCleanup.MAX_THRESHOLD_CHROMA)
    }

    @Test
    fun normalizesLowFrequencyPaperGradient() {
        val gray = intArrayOf(180, 195, 210, 225, 240)
        val pixels = IntArray(gray.size) { 0xff000000.toInt() or (gray[it] shl 16) or (gray[it] shl 8) or gray[it] }

        val cleaned = DocumentPaperCleanup.normalizePixels(
            width = gray.size,
            height = 1,
            pixels = pixels,
            background = FloatArray(gray.size) { gray[it].toFloat() },
            backgroundWidth = gray.size,
            backgroundHeight = 1,
        )

        val outputGray = cleaned.map { it and 0xff }
        val spread = outputGray.maxOf { it } - outputGray.minOf { it }
        assertTrue("Paper levels should converge after correction: $outputGray", spread <= 1)
        outputGray.forEach { assertTrue("Normalized paper should be near white, got $it", it in 247..249) }
    }

    @Test
    fun retainsDarkThinInkStrokes() {
        val width = 7
        val height = 3
        val paper = 0xffc8c8c8.toInt()
        val ink = 0xff141414.toInt()
        val pixels = IntArray(width * height) { paper }
        for (y in 0 until height) pixels[y * width + 3] = ink

        val cleaned = DocumentPaperCleanup.normalizePixels(
            width = width,
            height = height,
            pixels = pixels,
            background = floatArrayOf(200f),
            backgroundWidth = 1,
            backgroundHeight = 1,
        )

        for (y in 0 until height) {
            assertTrue("Dark stroke at row $y must remain dark", (cleaned[y * width + 3] and 0xff) < 40)
            assertTrue("Adjacent paper should be whitened", (cleaned[y * width + 2] and 0xff) >= 247)
        }
    }

    @Test
    fun leavesChromaticStampRgbUntouched() {
        val width = 3
        val stamp = 0xffc01835.toInt()
        val pixels = intArrayOf(0xffbebebe.toInt(), stamp, 0xffbebebe.toInt())

        val cleaned = DocumentPaperCleanup.normalizePixels(
            width = width,
            height = 1,
            pixels = pixels,
            background = floatArrayOf(190f),
            backgroundWidth = 1,
            backgroundHeight = 1,
        )

        assertEquals("Chromatic stamp RGB and alpha are preserved", stamp, cleaned[1])
    }

    @Test
    fun flatWhiteNoOpStillReturnsDistinctArray() {
        val pixels = intArrayOf(
            0xffffffff.toInt(), 0xffffffff.toInt(), 0xffffffff.toInt(),
            0xffffffff.toInt(), 0xffffffff.toInt(), 0xffffffff.toInt(),
        )

        val cleaned = DocumentPaperCleanup.normalizePixels(
            width = 3,
            height = 2,
            pixels = pixels,
            background = floatArrayOf(255f),
            backgroundWidth = 1,
            backgroundHeight = 1,
        )

        assertNotSame("Pure helper must allocate a new result", pixels, cleaned)
        assertTrue("A flat-white page should remain pixel-identical", pixels.contentEquals(cleaned))
    }

    @Test
    fun widenedPaperMaskWhitensMildTintButPreservesMoreChromaticMarks() {
        val mildPaperTint = 0xfff6e6d6.toInt() // chroma 32: inside the paper mask
        val coloredMark = 0xffffeedd.toInt() // chroma 34: outside the paper mask

        assertEquals(
            "Mild paper tint should be whitened",
            0xffffffff.toInt(),
            DocumentPaperCleanup.whitenThresholdedNearWhitePixel(mildPaperTint, aboveThreshold = true),
        )
        assertEquals(
            "More chromatic marks should remain unchanged",
            coloredMark,
            DocumentPaperCleanup.whitenThresholdedNearWhitePixel(coloredMark, aboveThreshold = true),
        )
    }

    @Test
    fun globalThresholdMaskWhitesNearWhiteNeutralPixelsOnly() {
        val paperArtifact = 0xfff2f2f2.toInt()
        assertEquals(
            "Near-white neutral paper becomes pure white",
            0xffffffff.toInt(),
            DocumentPaperCleanup.whitenThresholdedNearWhitePixel(paperArtifact, aboveThreshold = true),
        )
        assertEquals(
            "Pixels outside the global threshold mask remain unchanged",
            0xffe0e0e0.toInt(),
            DocumentPaperCleanup.whitenThresholdedNearWhitePixel(0xffe0e0e0.toInt(), aboveThreshold = false),
        )
        assertEquals(
            "A strongly colored stamp remains colored",
            0xfff5d89c.toInt(),
            DocumentPaperCleanup.whitenThresholdedNearWhitePixel(0xfff5d89c.toInt(), aboveThreshold = true),
        )
        assertEquals(
            "Alpha is preserved when neutral paper is whitened",
            0x80ffffff.toInt(),
            DocumentPaperCleanup.whitenThresholdedNearWhitePixel(0x80f2f2f2.toInt(), aboveThreshold = true),
        )
    }
}
