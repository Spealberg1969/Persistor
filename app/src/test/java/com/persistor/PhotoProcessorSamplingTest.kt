package com.persistor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoProcessorSamplingTest {
    @Test
    fun sampleSizeKeepsDecodedAreaWithinConfiguredBudget() {
        val width = 12_000
        val height = 9_000
        val budget = 2_000_000L

        val sample = bitmapSampleSize(width, height, budget)
        val decodedPixels = (width.toLong() / sample) * (height.toLong() / sample)

        var powerOfTwoRemainder = sample
        while (powerOfTwoRemainder > 1 && powerOfTwoRemainder % 2 == 0) powerOfTwoRemainder /= 2
        assertEquals(1, powerOfTwoRemainder)
        assertTrue("Decoded pixels $decodedPixels exceed $budget", decodedPixels <= budget)
        if (sample > 1) {
            val previous = sample / 2
            assertTrue((width.toLong() / previous) * (height.toLong() / previous) > budget)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidImageDimensionsAreRejected() {
        bitmapSampleSize(0, 1)
    }
}
