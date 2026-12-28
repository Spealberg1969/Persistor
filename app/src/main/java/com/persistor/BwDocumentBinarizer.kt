package com.persistor

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import kotlin.math.roundToInt

/** Converts a page into a black/white mask and packed MSB-first pixels (1 white, 0 black). */
internal object BwDocumentBinarizer {
    fun thresholdMask(bitmap: Bitmap, useOpenCv: Boolean): ByteArray {
        require(!bitmap.isRecycled) { "Cannot binarize a recycled bitmap" }
        val width = bitmap.width
        val height = bitmap.height
        require(width > 0 && height > 0) { "Bitmap dimensions must be positive" }
        require(width.toLong() * height <= Int.MAX_VALUE) { "Bitmap is too large to binarize" }

        return if (useOpenCv) thresholdWithOpenCv(bitmap) else thresholdWithKotlin(bitmap)
    }

    fun packWhiteMask(mask: ByteArray, width: Int, height: Int): ByteArray {
        require(mask.size == width * height) { "Binary pixel count does not match image dimensions" }
        val rowBytes = (width.toLong() + 7L) / 8L
        val packedSize = rowBytes * height
        require(packedSize <= Int.MAX_VALUE) { "Packed image is too large" }
        val packed = ByteArray(packedSize.toInt())
        val outputRowBytes = rowBytes.toInt()
        for (y in 0 until height) {
            val sourceOffset = y * width
            val outputOffset = y * outputRowBytes
            for (x in 0 until width) {
                if ((mask[sourceOffset + x].toInt() and 0xff) != 0) {
                    val byteIndex = outputOffset + x / 8
                    packed[byteIndex] = (packed[byteIndex].toInt() or (1 shl (7 - x % 8))).toByte()
                }
            }
        }
        return packed
    }

    internal fun thresholdGrayscale(gray: ByteArray, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        require(width.toLong() * height <= Int.MAX_VALUE) { "Image is too large to binarize" }
        require(gray.size == width * height) { "Grayscale pixel count does not match image dimensions" }

        val histogram = LongArray(256)
        for (pixel in gray) histogram[pixel.toInt() and 0xff]++

        val total = gray.size.toLong()
        var totalWeighted = 0L
        for (value in histogram.indices) totalWeighted += value * histogram[value]

        var backgroundWeight = 0L
        var backgroundWeighted = 0L
        var bestVariance = -1.0
        var threshold = 0
        for (value in histogram.indices) {
            backgroundWeight += histogram[value]
            if (backgroundWeight == 0L) continue
            val foregroundWeight = total - backgroundWeight
            if (foregroundWeight == 0L) break
            backgroundWeighted += value * histogram[value]
            val backgroundMean = backgroundWeighted.toDouble() / backgroundWeight
            val foregroundMean = (totalWeighted - backgroundWeighted).toDouble() / foregroundWeight
            val meanDifference = backgroundMean - foregroundMean
            val variance = backgroundWeight.toDouble() * foregroundWeight * meanDifference * meanDifference
            if (variance > bestVariance) {
                bestVariance = variance
                threshold = value
            }
        }

        return ByteArray(gray.size) { index ->
            if ((gray[index].toInt() and 0xff) > threshold) 0xff.toByte() else 0
        }
    }

    private fun thresholdWithOpenCv(bitmap: Bitmap): ByteArray {
        val rgba = Mat()
        val gray = Mat()
        val mask = Mat()
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.threshold(gray, mask, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            val pixels = ByteArray(bitmap.width * bitmap.height)
            check(mask.get(0, 0, pixels) > 0) { "OpenCV returned no binary threshold mask" }
            return pixels
        } finally {
            rgba.release()
            gray.release()
            mask.release()
        }
    }

    private fun thresholdWithKotlin(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val gray = ByteArray(width * height)
        val row = IntArray(width)
        for (y in 0 until height) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1)
            val offset = y * width
            for (x in 0 until width) {
                val pixel = row[x]
                val red = (pixel ushr 16) and 0xff
                val green = (pixel ushr 8) and 0xff
                val blue = pixel and 0xff
                gray[offset + x] = (0.299 * red + 0.587 * green + 0.114 * blue)
                    .roundToInt()
                    .coerceIn(0, 255)
                    .toByte()
            }
        }
        return thresholdGrayscale(gray, width, height)
    }
}
