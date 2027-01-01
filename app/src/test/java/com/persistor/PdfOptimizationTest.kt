package com.persistor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfOptimizationTest {
    @Test
    fun stopsEncodingWhenSsimTargetIsReached() {
        val visited = mutableListOf<Int>()
        val reports = mutableListOf<PdfQualityIteration>()
        val choice = PdfQualitySearch.choose(
            targetSsim = 0.72,
            onIteration = { reports += it },
        ) { quality ->
            visited += quality
            byteArrayOf(quality.toByte()) to if (quality >= 72) 0.72 else 0.71
        }

        assertEquals(81, choice.quality)
        assertEquals(81, choice.bytes.single().toInt() and 0xFF)
        assertEquals(0.72, choice.ssim, 0.00001)
        assertTrue(choice.targetReached)
        assertEquals(visited.last(), choice.quality)
        assertEquals(visited.size, choice.iterations)
        assertEquals(2, choice.iterations)
        assertEquals(2, reports.size)
        reports.forEachIndexed { index, report ->
            assertEquals(index + 1, report.index)
            assertEquals(visited[index], report.quality)
            assertTrue(report.elapsedMs >= 0)
        }
    }

    @Test
    fun usesBestSampleAndReportsWhenTargetCannotBeReachedWithinFourEncodes() {
        val visited = mutableListOf<Int>()
        val choice = PdfQualitySearch.choose(targetSsim = 0.99) { quality ->
            visited += quality
            byteArrayOf(quality.toByte()) to quality / 100.0
        }

        assertEquals(95, choice.quality)
        assertEquals(0.95, choice.ssim, 0.00001)
        assertFalse(choice.targetReached)
        assertEquals(4, choice.iterations)
        assertEquals(4, visited.size)
    }

    @Test
    fun returnsBestMeasuredQualityWhenMaximumQualityScoresLower() {
        val choice = PdfQualitySearch.choose(targetSsim = 0.99) { quality ->
            byteArrayOf(quality.toByte()) to when (quality) {
                81 -> 0.94
                95 -> 0.90
                else -> 0.91
            }
        }

        assertEquals(81, choice.quality)
        assertEquals(0.94, choice.ssim, 0.00001)
        assertFalse(choice.targetReached)
        assertEquals(4, choice.iterations)
    }

    @Test
    fun mapsOnlyPdfCompatibleJpegCodecsDirectly() {
        assertEquals(PdfJpegCodec.ANDROID_JPEG, pdfJpegCodecFor(CompressionMethod.ANDROID))
        assertEquals(PdfJpegCodec.MOZJPEG, pdfJpegCodecFor(CompressionMethod.MOZJPEG))
        assertTrue(CompressionMethod.ANDROID.supportsDirectPdfJpeg())
        assertTrue(CompressionMethod.MOZJPEG.supportsDirectPdfJpeg())
    }

    @Test
    fun unsupportedImageFormatsUsePdfCompatibleAndroidJpegFallback() {
        listOf(
            CompressionMethod.WEBP,
            CompressionMethod.JPEG_XL,
            CompressionMethod.HEIF,
            CompressionMethod.AVIF,
        ).forEach { method ->
            assertEquals(PdfJpegCodec.ANDROID_JPEG, pdfJpegCodecFor(method))
            assertFalse(method.supportsDirectPdfJpeg())
        }
    }
}
