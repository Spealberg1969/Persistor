package com.persistor

import android.graphics.Bitmap
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Flattens broad paper illumination and clips near-white neutral pixels to pure white without
 * locating or transforming the page. Native loading is delegated to [OpenCvRuntime].
 */
object DocumentPaperCleanup {
    private const val MAX_BACKGROUND_EDGE = 640
    private const val PAPER_WHITE = 248f
    internal const val PAPER_THRESHOLD = 232
    internal const val MAX_THRESHOLD_CHROMA = 32
    private const val THRESHOLD_BATCH_ROWS = 32
    private const val MIN_NEUTRAL_LUMA = 100f
    private const val MAX_BACKGROUND_CHROMA = 32
    private const val FULL_PROTECTION_CHROMA = 14
    private const val NO_ADJUSTMENT_CHROMA = 32

    /**
     * Returns a distinct, mutable ARGB_8888 bitmap. Failures are propagated to the caller;
     * no input bitmap is substituted or recycled.
     */
    fun clean(bitmap: Bitmap): Bitmap {
        require(!bitmap.isRecycled) { "Cannot clean a recycled bitmap" }
        require(bitmap.width > 0 && bitmap.height > 0) { "Bitmap must have positive dimensions" }
        check(OpenCvRuntime.ensureLoaded()) { "OpenCV native runtime failed to initialize" }

        var reduced: Bitmap? = null
        try {
            val scale = min(1.0, MAX_BACKGROUND_EDGE.toDouble() / max(bitmap.width, bitmap.height))
            val reducedWidth = max(1, (bitmap.width * scale).roundToInt())
            val reducedHeight = max(1, (bitmap.height * scale).roundToInt())
            val backgroundBitmap = if (reducedWidth == bitmap.width && reducedHeight == bitmap.height) {
                bitmap
            } else {
                Bitmap.createScaledBitmap(bitmap, reducedWidth, reducedHeight, true).also { reduced = it }
            }
            val background = estimateBackground(backgroundBitmap) ?: return copyBitmap(bitmap)

            val output = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            var grayMat: Mat? = null
            var thresholdMaskMat: Mat? = null
            try {
                val batchCapacity = bitmap.width * min(THRESHOLD_BATCH_ROWS, bitmap.height)
                val sourcePixels = IntArray(batchCapacity)
                val outputPixels = IntArray(batchCapacity)
                val grayValues = ByteArray(batchCapacity)
                val maskValues = ByteArray(batchCapacity)
                val gray = Mat().also { grayMat = it }
                val thresholdMask = Mat().also { thresholdMaskMat = it }
                var top = 0
                while (top < bitmap.height) {
                    val rows = min(THRESHOLD_BATCH_ROWS, bitmap.height - top)
                    val pixelCount = bitmap.width * rows
                    bitmap.getPixels(sourcePixels, 0, bitmap.width, 0, top, bitmap.width, rows)

                    for (y in 0 until rows) {
                        val sourceY = top + y
                        val by = backgroundCoordinate(sourceY, bitmap.height, background.height)
                        val rowOffset = y * bitmap.width
                        for (x in 0 until bitmap.width) {
                            val index = rowOffset + x
                            val bx = backgroundCoordinate(x, bitmap.width, background.width)
                            val localPaper = sampleBackground(background.values, background.width, background.height, bx, by)
                            val normalized = normalizeArgbPixel(sourcePixels[index], localPaper)
                            outputPixels[index] = normalized
                            val red = (normalized ushr 16) and 0xff
                            val green = (normalized ushr 8) and 0xff
                            val blue = normalized and 0xff
                            grayValues[index] = luminance(red, green, blue).roundToInt().coerceIn(0, 255).toByte()
                        }
                    }

                    gray.create(rows, bitmap.width, CvType.CV_8UC1)
                    thresholdMask.create(rows, bitmap.width, CvType.CV_8UC1)
                    val grayBatch = if (pixelCount == batchCapacity) grayValues else grayValues.copyOf(pixelCount)
                    val maskBatch = if (pixelCount == batchCapacity) maskValues else ByteArray(pixelCount)
                    check(gray.put(0, 0, grayBatch) > 0) { "OpenCV rejected grayscale paper samples" }
                    Imgproc.threshold(
                        gray,
                        thresholdMask,
                        PAPER_THRESHOLD.toDouble(),
                        255.0,
                        Imgproc.THRESH_BINARY,
                    )
                    check(thresholdMask.get(0, 0, maskBatch) > 0) { "OpenCV returned no paper threshold mask" }
                    for (index in 0 until pixelCount) {
                        if ((maskBatch[index].toInt() and 0xff) != 0) {
                            outputPixels[index] = whitenThresholdedNearWhitePixel(outputPixels[index], true)
                        }
                    }
                    output.setPixels(outputPixels, 0, bitmap.width, 0, top, bitmap.width, rows)
                    top += rows
                }
                return output
            } catch (failure: Throwable) {
                output.recycle()
                throw failure
            } finally {
                grayMat?.release()
                thresholdMaskMat?.release()
            }
        } finally {
            if (reduced != null && reduced !== bitmap && !reduced!!.isRecycled) reduced!!.recycle()
        }
    }

    private fun copyBitmap(source: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        try {
            val row = IntArray(source.width)
            for (y in 0 until source.height) {
                source.getPixels(row, 0, source.width, 0, y, source.width, 1)
                output.setPixels(row, 0, source.width, 0, y, source.width, 1)
            }
            return output
        } catch (failure: Throwable) {
            output.recycle()
            throw failure
        }
    }

    /** Estimate a low-frequency neutral-paper luminance field from a bounded-size image. */
    private fun estimateBackground(bitmap: Bitmap): BackgroundField? {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        val weightedLuminance = FloatArray(pixels.size)
        val candidateWeight = FloatArray(pixels.size)
        var candidateCount = 0
        for (index in pixels.indices) {
            val color = pixels[index]
            if ((color ushr 24) == 0) continue
            val red = (color ushr 16) and 0xff
            val green = (color ushr 8) and 0xff
            val blue = color and 0xff
            val chroma = max(red, max(green, blue)) - min(red, min(green, blue))
            if (chroma > MAX_BACKGROUND_CHROMA) continue

            val luminance = luminance(red, green, blue)
            val weight = ((luminance - MIN_NEUTRAL_LUMA) / (255f - MIN_NEUTRAL_LUMA)).coerceIn(0f, 1f)
            if (weight <= 0f) continue
            weightedLuminance[index] = luminance * weight
            candidateWeight[index] = weight
            candidateCount++
        }
        if (candidateCount == 0) return null

        var weighted: Mat? = null
        var weights: Mat? = null
        var blurredWeighted: Mat? = null
        var blurredWeights: Mat? = null
        try {
            val weightedMat = Mat(height, width, CvType.CV_32FC1).also { weighted = it }
            val weightsMat = Mat(height, width, CvType.CV_32FC1).also { weights = it }
            val blurredWeightedMat = Mat().also { blurredWeighted = it }
            val blurredWeightsMat = Mat().also { blurredWeights = it }
            check(weightedMat.put(0, 0, weightedLuminance) > 0) { "OpenCV rejected paper luminance samples" }
            check(weightsMat.put(0, 0, candidateWeight) > 0) { "OpenCV rejected paper confidence samples" }

            // Blur only the bounded estimation maps, not the source image. The normalized
            // weighted average excludes dark ink; the smaller scale follows uneven paper
            // illumination more locally while keeping writing out of the correction field.
            val sigma = (min(width, height) * 0.025).coerceIn(2.0, 12.0)
            val kernel = Size(0.0, 0.0)
            Imgproc.GaussianBlur(weightedMat, blurredWeightedMat, kernel, sigma, sigma)
            Imgproc.GaussianBlur(weightsMat, blurredWeightsMat, kernel, sigma, sigma)

            val numerator = FloatArray(pixels.size)
            val denominator = FloatArray(pixels.size)
            check(blurredWeightedMat.get(0, 0, numerator) > 0) { "OpenCV returned no background luminance" }
            check(blurredWeightsMat.get(0, 0, denominator) > 0) { "OpenCV returned no background confidence" }
            val field = FloatArray(pixels.size)
            for (index in field.indices) {
                field[index] = if (denominator[index] > 1e-5f) {
                    (numerator[index] / denominator[index]).coerceIn(1f, 255f)
                } else {
                    255f
                }
            }
            return BackgroundField(width, height, field)
        } finally {
            weighted?.release()
            weights?.release()
            blurredWeighted?.release()
            blurredWeights?.release()
        }
    }

    private data class BackgroundField(val width: Int, val height: Int, val values: FloatArray)

    private fun backgroundCoordinate(position: Int, sourceLength: Int, fieldLength: Int): Float =
        (((position + 0.5f) * fieldLength / sourceLength) - 0.5f).coerceIn(0f, (fieldLength - 1).toFloat())

    private fun sampleBackground(values: FloatArray, width: Int, height: Int, x: Float, y: Float): Float {
        val x0 = x.toInt().coerceIn(0, width - 1)
        val y0 = y.toInt().coerceIn(0, height - 1)
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val fx = x - x0
        val fy = y - y0
        val top = values[y0 * width + x0] * (1f - fx) + values[y0 * width + x1] * fx
        val bottom = values[y1 * width + x0] * (1f - fx) + values[y1 * width + x1] * fx
        return top * (1f - fy) + bottom * fy
    }

    private fun luminance(red: Int, green: Int, blue: Int): Float =
        0.299f * red + 0.587f * green + 0.114f * blue

    /** Pure ARGB pixel transform. Kept independent of Bitmap/OpenCV for local JVM tests. */
    internal fun normalizeArgbPixel(argb: Int, estimatedPaperLuminance: Float): Int {
        val alpha = (argb ushr 24) and 0xff
        if (alpha == 0) return argb
        val red = (argb ushr 16) and 0xff
        val green = (argb ushr 8) and 0xff
        val blue = argb and 0xff
        val chroma = max(red, max(green, blue)) - min(red, min(green, blue))
        if (chroma >= NO_ADJUSTMENT_CHROMA) return argb

        val neutralProtection = if (chroma <= FULL_PROTECTION_CHROMA) {
            1f
        } else {
            (NO_ADJUSTMENT_CHROMA - chroma).toFloat() / (NO_ADJUSTMENT_CHROMA - FULL_PROTECTION_CHROMA)
        }
        val paper = estimatedPaperLuminance.coerceIn(1f, 255f)
        val reference = max(PAPER_WHITE, paper)
        val gray = luminance(red, green, blue)
        val normalizedGray = (reference + (gray - paper) * (reference / paper)).coerceIn(0f, 255f)
        val shift = (normalizedGray - gray) * neutralProtection

        fun adjusted(channel: Int): Int = (channel + shift).roundToInt().coerceIn(0, 255)
        return (alpha shl 24) or (adjusted(red) shl 16) or (adjusted(green) shl 8) or adjusted(blue)
    }

    /** Apply the OpenCV global-threshold mask without flattening darker detail or colored marks. */
    internal fun whitenThresholdedNearWhitePixel(argb: Int, aboveThreshold: Boolean): Int {
        if (!aboveThreshold) return argb
        val alpha = (argb ushr 24) and 0xff
        if (alpha == 0) return argb
        val red = (argb ushr 16) and 0xff
        val green = (argb ushr 8) and 0xff
        val blue = argb and 0xff
        val chroma = max(red, max(green, blue)) - min(red, min(green, blue))
        if (chroma > MAX_THRESHOLD_CHROMA) return argb
        return (alpha shl 24) or 0x00ffffff
    }

    /**
     * Pure array-level seam for tests and callers without Android/OpenCV JNI. Each background
     * sample is linearly interpolated over the source image; the returned array is always new.
     */
    internal fun normalizePixels(
        width: Int,
        height: Int,
        pixels: IntArray,
        background: FloatArray,
        backgroundWidth: Int,
        backgroundHeight: Int,
    ): IntArray {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        require(backgroundWidth > 0 && backgroundHeight > 0) { "Background dimensions must be positive" }
        require(pixels.size == width * height) { "Pixel count does not match image dimensions" }
        require(background.size == backgroundWidth * backgroundHeight) { "Background count does not match dimensions" }

        val result = IntArray(pixels.size)
        for (y in 0 until height) {
            val by = backgroundCoordinate(y, height, backgroundHeight)
            for (x in 0 until width) {
                val bx = backgroundCoordinate(x, width, backgroundWidth)
                result[y * width + x] = normalizeArgbPixel(
                    pixels[y * width + x],
                    sampleBackground(background, backgroundWidth, backgroundHeight, bx, by),
                )
            }
        }
        return result
    }
}
