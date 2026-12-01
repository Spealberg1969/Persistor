package com.persistor

import org.junit.Assert.assertEquals
import org.junit.Test

class DocumentTextDensityEstimatorTest {
    @Test
    fun largerPreviewGlyphsSelectSmallerOutputProfile() {
        assertEquals(DocumentCaptureProfile.SCREEN, DocumentTextDensityEstimator.recommendProfile(480, 10f))
        assertEquals(DocumentCaptureProfile.STANDARD, DocumentTextDensityEstimator.recommendProfile(480, 4f))
        assertEquals(DocumentCaptureProfile.PRINT, DocumentTextDensityEstimator.recommendProfile(480, 2f))
    }

    @Test
    fun uncertainOrInvalidMeasurementUsesSafeStandardProfile() {
        assertEquals(DocumentCaptureProfile.STANDARD, DocumentTextDensityEstimator.recommendProfile(480, null))
        assertEquals(DocumentCaptureProfile.STANDARD, DocumentTextDensityEstimator.recommendProfile(480, Float.NaN))
        assertEquals(DocumentCaptureProfile.STANDARD, DocumentTextDensityEstimator.recommendProfile(0, 4f))
    }
}
