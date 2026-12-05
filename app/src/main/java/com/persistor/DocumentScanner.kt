package com.persistor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Normalized axis-aligned crop rectangle in viewport coordinates (all values 0..1). */
data class DocumentFrame(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/** Integer pixel bounds using an exclusive right and bottom edge. */
data class DocumentPixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal const val MIN_DOCUMENT_FRAME_SIZE = 0.08f
private const val DEFAULT_FRAME_MARGIN = 0.08f

/** A centered A4-shaped frame, oriented to the viewport and fitted within 8% margins. */
internal fun defaultDocumentFrame(viewportWidth: Int, viewportHeight: Int): DocumentFrame {
    require(viewportWidth > 0 && viewportHeight > 0)
    val viewportAspect = viewportWidth.toFloat() / viewportHeight
    val paperAspect = if (viewportAspect >= 1f) 297f / 210f else 210f / 297f
    val normalizedAspect = paperAspect / viewportAspect
    val available = 1f - 2f * DEFAULT_FRAME_MARGIN
    val width: Float
    val height: Float
    if (normalizedAspect >= 1f) {
        width = available
        height = width / normalizedAspect
    } else {
        height = available
        width = height * normalizedAspect
    }
    val left = (1f - width) / 2f
    val top = (1f - height) / 2f
    return DocumentFrame(left, top, left + width, top + height)
}

/** Reorients the frame on viewport rotation while preserving its center and normalized area. */
internal fun reflowDocumentFrameForViewport(
    frame: DocumentFrame,
    previousViewportAspect: Float,
    newViewportAspect: Float,
): DocumentFrame {
    require(previousViewportAspect > 0f && newViewportAspect > 0f)
    val previousPhysicalAspect = frame.width / frame.height * previousViewportAspect
    val orientationChanged = (previousViewportAspect < 1f && newViewportAspect > 1f) ||
        (previousViewportAspect > 1f && newViewportAspect < 1f)
    val newPhysicalAspect = if (orientationChanged) 1f / previousPhysicalAspect else previousPhysicalAspect
    val newWidth: Float
    val newHeight: Float
    if (orientationChanged) {
        val normalizedAspect = newPhysicalAspect / newViewportAspect
        val area = frame.width * frame.height
        newWidth = sqrt(area * normalizedAspect)
        newHeight = sqrt(area / normalizedAspect)
    } else {
        newWidth = newPhysicalAspect * frame.height / newViewportAspect
        newHeight = frame.height
    }
    return clampDocumentFrame(frame.copy(
        left = frame.centerX - newWidth / 2f,
        top = frame.centerY - newHeight / 2f,
        right = frame.centerX + newWidth / 2f,
        bottom = frame.centerY + newHeight / 2f,
    ))
}

/** Uniformly scale from the center while dragging the lower-right corner. */
internal fun resizeDocumentFrameFromLowerRight(
    frame: DocumentFrame,
    pointerX: Float,
    pointerY: Float,
    minSize: Float = MIN_DOCUMENT_FRAME_SIZE,
): DocumentFrame {
    requireValidFrame(frame)
    require(minSize > 0f && minSize <= 1f)
    val halfWidth = frame.width / 2f
    val halfHeight = frame.height / 2f
    val vx = pointerX - frame.centerX
    val vy = pointerY - frame.centerY
    val denominator = halfWidth * halfWidth + halfHeight * halfHeight
    val requestedScale = if (denominator <= 0f) 1f else
        (vx * halfWidth + vy * halfHeight) / denominator
    val maxScale = min(
        min(frame.centerX, 1f - frame.centerX) / halfWidth,
        min(frame.centerY, 1f - frame.centerY) / halfHeight,
    ).coerceAtLeast(0f)
    val minScale = max(minSize / frame.width, minSize / frame.height)
    val scale = requestedScale.coerceIn(minScale.coerceAtMost(maxScale), maxScale)
    val newHalfWidth = halfWidth * scale
    val newHalfHeight = halfHeight * scale
    return DocumentFrame(
        frame.centerX - newHalfWidth,
        frame.centerY - newHalfHeight,
        frame.centerX + newHalfWidth,
        frame.centerY + newHalfHeight,
    )
}

/** Change only height; the top edge and horizontal bounds remain fixed. */
internal fun dragDocumentFrameBottom(
    frame: DocumentFrame,
    pointerY: Float,
    minHeight: Float = MIN_DOCUMENT_FRAME_SIZE,
): DocumentFrame {
    requireValidFrame(frame)
    require(minHeight > 0f && minHeight <= 1f)
    return frame.copy(bottom = pointerY.coerceIn(frame.top + minHeight, 1f))
}

internal fun clampDocumentFrame(frame: DocumentFrame, minSize: Float = MIN_DOCUMENT_FRAME_SIZE): DocumentFrame {
    require(minSize > 0f && minSize <= 1f)
    val left = frame.left.coerceIn(0f, 1f - minSize)
    val top = frame.top.coerceIn(0f, 1f - minSize)
    val right = frame.right.coerceIn(left + minSize, 1f)
    val bottom = frame.bottom.coerceIn(top + minSize, 1f)
    return DocumentFrame(left, top, right, bottom)
}

private fun requireValidFrame(frame: DocumentFrame) {
    require(
        frame.left.isFinite() && frame.top.isFinite() && frame.right.isFinite() && frame.bottom.isFinite(),
    ) { "Document frame coordinates must be finite" }
    require(frame.left >= 0f && frame.top >= 0f && frame.right <= 1f && frame.bottom <= 1f)
    require(frame.left < frame.right && frame.top < frame.bottom) { "Document frame edges are inverted" }
    require(frame.right - frame.left >= MIN_DOCUMENT_FRAME_SIZE)
    require(frame.bottom - frame.top >= MIN_DOCUMENT_FRAME_SIZE)
}

internal fun validateDocumentFrame(frame: DocumentFrame) = requireValidFrame(frame)

/** Map viewport coordinates through center-fill into the oriented source image. */
internal fun mapViewportFrameToSource(
    frame: DocumentFrame,
    sourceAspect: Float,
    viewportAspect: Float,
): DocumentFrame {
    require(sourceAspect > 0f && viewportAspect > 0f)
    if (sourceAspect > viewportAspect) {
        val visibleFraction = (viewportAspect / sourceAspect).coerceIn(0f, 1f)
        return clampDocumentFrame(frame.copy(
            left = (frame.left - 0.5f) * visibleFraction + 0.5f,
            right = (frame.right - 0.5f) * visibleFraction + 0.5f,
        ), minSize = 0.000001f)
    }
    val visibleFraction = (sourceAspect / viewportAspect).coerceIn(0f, 1f)
    return clampDocumentFrame(frame.copy(
        top = (frame.top - 0.5f) * visibleFraction + 0.5f,
        bottom = (frame.bottom - 0.5f) * visibleFraction + 0.5f,
    ), minSize = 0.000001f)
}

/** Convert normalized source-frame bounds to a nonempty axis-aligned pixel crop. */
internal fun documentFrameToPixelRect(frame: DocumentFrame, sourceWidth: Int, sourceHeight: Int): DocumentPixelRect {
    require(sourceWidth > 0 && sourceHeight > 0)
    val bounded = clampDocumentFrame(frame, minSize = 0.000001f)
    val left = floor(bounded.left * sourceWidth).toInt().coerceIn(0, sourceWidth - 1)
    val top = floor(bounded.top * sourceHeight).toInt().coerceIn(0, sourceHeight - 1)
    val right = ceil(bounded.right * sourceWidth).toInt().coerceIn(left + 1, sourceWidth)
    val bottom = ceil(bounded.bottom * sourceHeight).toInt().coerceIn(top + 1, sourceHeight)
    return DocumentPixelRect(left, top, right, bottom)
}

enum class DocumentCaptureProfile(
    val key: String,
    val title: String,
    val maxLongEdge: Int,
    val maxBytes: Int,
) {
    SCREEN("screen", "Экран · 1000 px / 200 КБ", 1000, 200 * 1024),
    STANDARD("standard", "Обычный · 1600 px / 450 КБ", 1600, 450 * 1024),
    PRINT("print", "Печать · 2400 px / 1,2 МБ", 2400, 1200 * 1024);

    companion object {
        fun fromKey(key: String?): DocumentCaptureProfile = entries.firstOrNull { it.key == key } ?: STANDARD
    }
}

private const val MIN_PAPER_CLEANUP_CAPTURE_EDGE = 2400

data class DocumentCaptureSettings(
    val enabled: Boolean = true,
    val profile: DocumentCaptureProfile = DocumentCaptureProfile.STANDARD,
    val autoResolution: Boolean = true,
    val cleanupPaper: Boolean = true,
)

data class DocumentCaptureSize(val width: Int, val height: Int) {
    val longEdge: Int get() = max(width, height)
    val area: Long get() = width.toLong() * height
    val landscapeAspect: Float get() = max(width, height).toFloat() / min(width, height).coerceAtLeast(1)
}

internal fun DocumentCaptureProfile.selectCaptureSize(
    sizes: List<DocumentCaptureSize>,
    paperCleanupEnabled: Boolean = true,
): DocumentCaptureSize? {
    val valid = sizes.filter { it.width > 0 && it.height > 0 }
    val profileMinimum = (maxLongEdge * 1.5f).roundToInt()
    val minimumCaptureEdge = if (paperCleanupEnabled) {
        max(MIN_PAPER_CLEANUP_CAPTURE_EDGE, profileMinimum)
    } else profileMinimum
    val adequate = valid.filter { it.longEdge >= minimumCaptureEdge }
    if (adequate.isEmpty()) return valid.maxByOrNull { it.area }
    val nearFourByThree = adequate.filter { it.landscapeAspect in 1.18f..1.55f }
    val candidates = nearFourByThree.ifEmpty { adequate }
    return candidates.minWithOrNull(compareBy<DocumentCaptureSize> { it.longEdge }.thenBy { it.area })
}

internal data class JpegByteFit(
    val bytes: ByteArray,
    val quality: Int,
    val targetReached: Boolean,
    val minQualityBytes: ByteArray,
)

/** Maximizes JPEG quality under a byte cap without assuming linear file-size behavior. */
internal object JpegByteTargetSearch {
    fun choose(
        targetBytes: Int,
        minQuality: Int = 45,
        maxQuality: Int = 95,
        iterations: Int = 7,
        encode: (quality: Int) -> ByteArray,
    ): JpegByteFit {
        require(targetBytes > 0 && minQuality in 1..100 && maxQuality in minQuality..100)
        var low = minQuality
        val atMaximum = encode(maxQuality)
        if (atMaximum.size <= targetBytes) {
            val atMinimum = if (minQuality == maxQuality) atMaximum else encode(minQuality)
            return JpegByteFit(atMaximum, maxQuality, true, atMinimum)
        }
        var high = maxQuality - 1
        var best: Pair<Int, ByteArray>? = null
        var minBytes: ByteArray? = null
        for (iteration in 0 until iterations.coerceIn(1, 12)) {
            if (low > high) break
            val quality = (low + high) / 2
            val bytes = encode(quality)
            if (quality == minQuality) minBytes = bytes
            if (bytes.size <= targetBytes) {
                if (best == null || quality > best!!.first) best = quality to bytes
                low = quality + 1
            } else {
                high = quality - 1
            }
        }
        if (minBytes == null) minBytes = encode(minQuality)
        val fitting = best
        return if (fitting != null) JpegByteFit(fitting.second, fitting.first, true, minBytes!!)
        else JpegByteFit(minBytes!!, minQuality, false, minBytes!!)
    }
}

data class DocumentImageResult(
    val bytes: ByteArray,
    val cropped: Boolean,
    val cleanupApplied: Boolean,
    val targetReached: Boolean?,
    val quality: Int,
    val width: Int,
    val height: Int,
)

/** Axis-aligned manual frame crop, resize, and bounded-size JPEG encoding for camera captures. */
object DocumentImageProcessor {
    private const val MIN_LONG_EDGE = 720

    /**
     * Applies EXIF orientation and crops the provided normalized viewport frame (or an A4 default).
     * Each target-size attempt is resized first, then paper-cleaned, stamped, and encoded.
     */
    fun processJpeg(
        jpeg: ByteArray,
        profile: DocumentCaptureProfile,
        stamp: CameraOverlaySettings,
        timestampMillis: Long,
        fitByteTarget: Boolean,
        frame: DocumentFrame? = null,
        manualViewportAspect: Float? = null,
        cleanupPaper: Boolean = true,
        outputFormat: CompressionMethod = CompressionMethod.ANDROID,
        cacheDir: File,
    ): DocumentImageResult {
        frame?.let(::validateDocumentFrame)
        val exifOrientation = ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
        val decoded = decodeSampledBitmap(jpeg)
        var oriented = decoded
        try {
            oriented = decoded.applyExifOrientation(exifOrientation)
            val viewportAspect = manualViewportAspect?.takeIf { it > 0f }
                ?: oriented.width.toFloat() / oriented.height
            val viewportFrame = frame ?: defaultDocumentFrame(
                viewportWidth = (viewportAspect * 10000f).roundToInt().coerceAtLeast(1),
                viewportHeight = 10000,
            )
            val sourceFrame = mapViewportFrameToSource(
                viewportFrame,
                sourceAspect = oriented.width.toFloat() / oriented.height,
                viewportAspect = viewportAspect,
            )
            val cropRect = documentFrameToPixelRect(sourceFrame, oriented.width, oriented.height)
            val cropped = Bitmap.createBitmap(oriented, cropRect.left, cropRect.top, cropRect.width, cropRect.height)
            try {
                var edge = min(profile.maxLongEdge, max(cropped.width, cropped.height))
                var final: EncodedAtEdge? = null
                var attemptNumber = 0
                while (attemptNumber++ < 5) {
                    val attempt = encodeAtEdge(
                        cropped,
                        edge,
                        profile,
                        stamp,
                        timestampMillis,
                        fitByteTarget,
                        cleanupPaper,
                        outputFormat,
                        cacheDir,
                    )
                    final = attempt
                    if (attempt.targetReached != false || edge <= MIN_LONG_EDGE) break
                    val minSize = attempt.minQualitySize.coerceAtLeast(1)
                    val ratio = (sqrt(profile.maxBytes.toDouble() / minSize) * 0.91).coerceIn(0.55, 0.88)
                    val next = max(MIN_LONG_EDGE, (edge * ratio).roundToInt())
                    if (next >= edge) break
                    edge = next
                }
                val result = final ?: error("Не удалось сформировать файл изображения")
                return DocumentImageResult(
                    bytes = result.bytes,
                    cropped = true,
                    cleanupApplied = result.cleanupApplied,
                    targetReached = if (fitByteTarget) result.targetReached else null,
                    quality = result.quality,
                    width = result.width,
                    height = result.height,
                )
            } finally {
                if (cropped !== oriented) cropped.recycle()
            }
        } finally {
            if (oriented !== decoded && !oriented.isRecycled) oriented.recycle()
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private data class EncodedAtEdge(
        val bytes: ByteArray,
        val quality: Int,
        val targetReached: Boolean?,
        val minQualitySize: Int,
        val width: Int,
        val height: Int,
        val cleanupApplied: Boolean,
    )

    private fun encodeAtEdge(
        source: Bitmap,
        edge: Int,
        profile: DocumentCaptureProfile,
        stamp: CameraOverlaySettings,
        timestampMillis: Long,
        fitByteTarget: Boolean,
        cleanupPaper: Boolean,
        outputFormat: CompressionMethod,
        cacheDir: File,
    ): EncodedAtEdge {
        val scaled = scaledCopy(source, edge)
        var cleaned: Bitmap? = null
        try {
            val outputBitmap = if (cleanupPaper) {
                try {
                    DocumentPaperCleanup.clean(scaled).also { cleaned = it }
                } catch (failure: OutOfMemoryError) {
                    throw failure
                } catch (_: Exception) {
                    scaled
                } catch (_: LinkageError) {
                    scaled
                }
            } else scaled
            CameraOverlayRenderer.drawOnBitmap(outputBitmap, stamp, timestampMillis)
            if (!fitByteTarget) {
                val bytes = CameraPhotoEncoder.encode(outputBitmap, outputFormat, 95, cacheDir)
                return EncodedAtEdge(
                    bytes, 95, null, bytes.size, outputBitmap.width, outputBitmap.height, cleaned != null,
                )
            }
            val fit = JpegByteTargetSearch.choose(profile.maxBytes) { quality ->
                CameraPhotoEncoder.encode(outputBitmap, outputFormat, quality, cacheDir)
            }
            return EncodedAtEdge(
                fit.bytes,
                fit.quality,
                fit.targetReached,
                fit.minQualityBytes.size,
                outputBitmap.width,
                outputBitmap.height,
                cleaned != null,
            )
        } finally {
            cleaned?.let { if (it !== scaled && !it.isRecycled) it.recycle() }
            scaled.recycle()
        }
    }

    private fun scaledCopy(source: Bitmap, maxEdge: Int): Bitmap {
        val scale = min(1f, maxEdge.toFloat() / max(source.width, source.height))
        val w = max(1, (source.width * scale).roundToInt())
        val h = max(1, (source.height * scale).roundToInt())
        val scaled = if (w == source.width && h == source.height) source else Bitmap.createScaledBitmap(source, w, h, true)
        if (scaled === source) return source.copy(Bitmap.Config.ARGB_8888, true)
            ?: error("Не удалось подготовить bitmap для кодирования")
        if (scaled.isMutable) return scaled
        val mutable = scaled.copy(Bitmap.Config.ARGB_8888, true)
        scaled.recycle()
        return mutable ?: error("Не удалось подготовить bitmap для кодирования")
    }

}
