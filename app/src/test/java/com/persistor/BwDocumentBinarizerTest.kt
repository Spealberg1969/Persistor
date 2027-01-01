package com.persistor

import org.junit.Assert.assertEquals
import org.junit.Test

class BwDocumentBinarizerTest {
    @Test
    fun otsuSeparatesDarkInkFromBrightPaper() {
        val width = 32
        val height = 24
        val gray = ByteArray(width * height) { 0xc8.toByte() }
        for (x in 12..19) gray[12 * width + x] = 0x28

        val mask = BwDocumentBinarizer.thresholdGrayscale(gray, width, height)

        assertEquals(0, mask[12 * width + 15].toInt() and 0xff)
        assertEquals(0xff, mask[0].toInt() and 0xff)
    }

}
