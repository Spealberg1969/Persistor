package com.persistor

import android.graphics.Bitmap
import android.graphics.Matrix
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A preview-only estimate of printed mark size inside the user-defined frame. */
data class DocumentTextEstimate(
    val medianGlyphHeightPx: Float,
    val componentCount: Int,
    val recommendedProfile: DocumentCaptureProfile,
)

object DocumentTextDensityEstimator {
    private const val MAX_ANALYSIS_EDGE = 480
    private const val MIN_GLYPH_HEIGHT_FRACTION = 0.006f
    private const val TARGET_OUTPUT_GLYPH_HEIGHT = 10f

    /**
     * Measures connected dark components only inside [frame]. This never searches for document edges
     * and never changes frame geometry; the frame is the sole source of crop coordinates.
     */
    fun estimate(bitmap: Bitmap, frame: DocumentFrame): DocumentTextEstimate? {
        if (!OpenCvRuntime.ensureLoaded() || bitmap.width < 64 || bitmap.height < 64) return null
        val l = (frame.left * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1)
        val t = (frame.top * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1)
        val r = (frame.right * bitmap.width).roundToInt().coerceIn(l + 1, bitmap.width)
        val b = (frame.bottom * bitmap.height).roundToInt().coerceIn(t + 1, bitmap.height)
        val cropWidth = r - l
        val cropHeight = b - t
        val scale = min(1f, MAX_ANALYSIS_EDGE.toFloat() / max(cropWidth, cropHeight))
        val transform = if (scale < 1f) Matrix().apply { setScale(scale, scale) } else null
        val analysis = Bitmap.createBitmap(bitmap, l, t, cropWidth, cropHeight, transform, true)
        val mats = ArrayList<Mat>(7)
        try {
            fun createMat() = Mat().also(mats::add)
            val rgba = createMat()
            val gray = createMat()
            val softened = createMat()
            val binary = createMat()
            val labels = createMat()
            val stats = createMat()
            val centroids = createMat()
            Utils.bitmapToMat(analysis, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.GaussianBlur(gray, softened, Size(3.0, 3.0), 0.0)
            val blockSize = (min(31, min(analysis.width, analysis.height) / 3).let { if (it % 2 == 0) it - 1 else it }).coerceAtLeast(3)
            Imgproc.adaptiveThreshold(
                softened,
                binary,
                255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY_INV,
                blockSize,
                8.0,
            )
            val count = Imgproc.connectedComponentsWithStats(binary, labels, stats, centroids, 8, CvType.CV_32S)
            val minGlyphHeight = max(2, (analysis.height * MIN_GLYPH_HEIGHT_FRACTION).roundToInt())
            val maxGlyphHeight = max(minGlyphHeight + 1, (analysis.height * 0.18f).roundToInt())
            val heights = ArrayList<Int>(count)
            for (i in 1 until count) {
                val x = stats.get(i, Imgproc.CC_STAT_LEFT)[0].toInt()
                val y = stats.get(i, Imgproc.CC_STAT_TOP)[0].toInt()
                val w = stats.get(i, Imgproc.CC_STAT_WIDTH)[0].toInt()
                val h = stats.get(i, Imgproc.CC_STAT_HEIGHT)[0].toInt()
                val area = stats.get(i, Imgproc.CC_STAT_AREA)[0].toInt()
                if (h in minGlyphHeight..maxGlyphHeight && w in 1..(analysis.width * 0.30f).roundToInt().coerceAtLeast(1) &&
                    area >= 3 && area <= analysis.width * analysis.height / 100
                ) {
                    heights += h
                }
            }
            if (heights.size < 8) return null
            heights.sort()
            val median = if (heights.size % 2 == 0) {
                (heights[heights.size / 2 - 1] + heights[heights.size / 2]) / 2f
            } else heights[heights.size / 2].toFloat()
            return DocumentTextEstimate(
                medianGlyphHeightPx = median,
                componentCount = heights.size,
                recommendedProfile = recommendProfile(max(analysis.width, analysis.height), median),
            )
        } finally {
            if (analysis !== bitmap && !analysis.isRecycled) analysis.recycle()
            mats.forEach(Mat::release)
        }
    }

    internal fun recommendProfile(frameLongEdgePx: Int, medianGlyphHeightPx: Float?): DocumentCaptureProfile {
        if (frameLongEdgePx <= 0 || medianGlyphHeightPx == null || !medianGlyphHeightPx.isFinite() || medianGlyphHeightPx < 1f) {
            return DocumentCaptureProfile.STANDARD
        }
        val requiredLongEdge = (TARGET_OUTPUT_GLYPH_HEIGHT * frameLongEdgePx / medianGlyphHeightPx).roundToInt()
        return when {
            requiredLongEdge <= DocumentCaptureProfile.SCREEN.maxLongEdge -> DocumentCaptureProfile.SCREEN
            requiredLongEdge <= DocumentCaptureProfile.STANDARD.maxLongEdge -> DocumentCaptureProfile.STANDARD
            else -> DocumentCaptureProfile.PRINT
        }
    }
}
