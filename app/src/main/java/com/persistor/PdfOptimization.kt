package com.persistor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class PdfOptimizationReport(
    val pageCount: Int,
    val pagesBelowTarget: Int,
)

internal data class PdfQualityChoice(
    val quality: Int,
    val bytes: ByteArray,
    val ssim: Double,
    val targetReached: Boolean,
    val iterations: Int,
)

internal data class PdfQualityIteration(
    val index: Int,
    val quality: Int,
    val ssim: Double,
    val elapsedMs: Long,
)

internal fun pdfJpegCodecFor(method: CompressionMethod): PdfJpegCodec = when (method) {
    CompressionMethod.MOZJPEG -> PdfJpegCodec.MOZJPEG
    else -> PdfJpegCodec.ANDROID_JPEG
}

internal fun CompressionMethod.supportsDirectPdfJpeg(): Boolean = this in setOf(
    CompressionMethod.ANDROID,
    CompressionMethod.MOZJPEG,
)

/** Finds a JPEG quality that reaches the requested SSIM with a bounded number of encodes. */
internal object PdfQualitySearch {
    private const val MAX_BINARY_SEARCH_ITERATIONS = 3
    private const val MAX_ITERATIONS = 4

    fun choose(
        targetSsim: Double,
        minQuality: Int = 40,
        maxQuality: Int = 95,
        onIteration: ((PdfQualityIteration) -> Unit)? = null,
        encodeAndMeasure: (Int) -> Pair<ByteArray, Double>,
    ): PdfQualityChoice {
        require(targetSsim in 0.0..1.0)
        require(minQuality in 1..100 && maxQuality in minQuality..100)
        var low = minQuality
        var high = maxQuality
        var iterations = 0
        var best: PdfQualityChoice? = null
        var maximumQualityEvaluated = false

        while (low <= high && iterations < MAX_BINARY_SEARCH_ITERATIONS) {
            val quality = (low + high) / 2
            val startedAt = System.nanoTime()
            val (bytes, score) = encodeAndMeasure(quality)
            iterations++
            val result = PdfQualityChoice(
                quality = quality,
                bytes = bytes,
                ssim = score,
                targetReached = score >= targetSsim,
                iterations = iterations,
            )
            if (quality == maxQuality) maximumQualityEvaluated = true
            onIteration?.invoke(
                PdfQualityIteration(
                    index = iterations,
                    quality = quality,
                    ssim = score,
                    elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L,
                ),
            )
            if (result.targetReached) return result
            if (best == null || score > best.ssim) best = result
            low = quality + 1
        }

        if (iterations < MAX_ITERATIONS && !maximumQualityEvaluated) {
            val startedAt = System.nanoTime()
            val (bytes, score) = encodeAndMeasure(maxQuality)
            iterations++
            val result = PdfQualityChoice(
                quality = maxQuality,
                bytes = bytes,
                ssim = score,
                targetReached = score >= targetSsim,
                iterations = iterations,
            )
            onIteration?.invoke(
                PdfQualityIteration(
                    index = iterations,
                    quality = maxQuality,
                    ssim = score,
                    elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L,
                ),
            )
            if (result.targetReached) return result
            if (best == null || score > best.ssim) best = result
        }
        return requireNotNull(best) { "PdfQualitySearch did not evaluate any quality" }
            .copy(iterations = iterations)
    }
}

/** Renders PDF pages one at a time, re-encodes them as PDF-compatible JPEG, and writes a new PDF. */
internal object PdfOptimizer {
    private const val TARGET_DPI = 200f
    private const val MAX_RENDER_SIDE = 3_000
    private const val MAX_RENDER_PIXELS = 4_000_000L
    private const val MAX_PAGES = 500

    suspend fun compress(
        context: Context,
        sourceUri: Uri,
        destination: File,
        targetSsim: Double,
        codec: PdfJpegCodec,
        onPageProgress: (page: Int, total: Int) -> Unit,
        onQualityIteration: (page: Int, iteration: PdfQualityIteration) -> Unit = { _, _ -> },
    ): PdfOptimizationReport {
        require(targetSsim in 0.90..0.99) { tr(R.string.x_pdf_ssim_range) }
        val activeContext = currentCoroutineContext()
        val tempDir = File(context.cacheDir, "pdf-opt-${System.nanoTime()}")
        check(tempDir.mkdirs()) { tr(R.string.x_pdf_tmp) }
        val pages = mutableListOf<PdfJpegPage>()
        var outputComplete = false
        try {
            val descriptor = context.contentResolver.openFileDescriptor(sourceUri, "r")
                ?: error(tr(R.string.x_pdf_open, sourceUri.lastPathSegment ?: ""))
            try {
                val renderer = PdfRenderer(descriptor)
                try {
                    val pageCount = renderer.pageCount
                    require(pageCount in 1..MAX_PAGES) {
                        tr(R.string.x_pdf_pages, pageCount, MAX_PAGES)
                    }
                    var pagesBelowTarget = 0
                    for (index in 0 until pageCount) {
                        activeContext.ensureActive()
                        onPageProgress(index + 1, pageCount)
                        val page = renderer.openPage(index)
                        try {
                            val (bitmapWidth, bitmapHeight) = renderSize(page.width, page.height)
                            val reference = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
                            try {
                                reference.eraseColor(Color.WHITE)
                                page.render(reference, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                val choice = PdfQualitySearch.choose(
                                    targetSsim = targetSsim,
                                    onIteration = { onQualityIteration(index + 1, it) },
                                ) { quality ->
                                    activeContext.ensureActive()
                                    val bytes = PdfPageCompressor.encodeBitmap(reference, codec, quality)
                                    val decoded = BitmapFactory.decodeByteArray(
                                        bytes,
                                        0,
                                        bytes.size,
                                        BitmapFactory.Options().apply {
                                            inPreferredConfig = Bitmap.Config.ARGB_8888
                                            inScaled = false
                                        },
                                    ) ?: error(tr(R.string.x_pdf_check))
                                    val score = try {
                                        Ssim.compute(reference, decoded)
                                    } finally {
                                        decoded.recycle()
                                    }
                                    bytes to score
                                }
                                if (!choice.targetReached) pagesBelowTarget++
                                val jpegFile = File(tempDir, "page-${index + 1}.jpg")
                                jpegFile.outputStream().buffered().use { it.write(choice.bytes) }
                                pages += PdfJpegPage(
                                    file = jpegFile,
                                    width = reference.width,
                                    height = reference.height,
                                    pageWidthPoints = page.width.toFloat(),
                                    pageHeightPoints = page.height.toFloat(),
                                    marginPoints = 0f,
                                )
                            } finally {
                                if (!reference.isRecycled) reference.recycle()
                            }
                        } finally {
                            page.close()
                        }
                    }
                    PdfDocumentWriter.write(pages, destination)
                    outputComplete = true
                    return PdfOptimizationReport(pageCount, pagesBelowTarget)
                } finally {
                    renderer.close()
                }
            } finally {
                descriptor.close()
            }
        } finally {
            pages.forEach { it.file.delete() }
            tempDir.deleteRecursively()
            if (!outputComplete) destination.delete()
        }
    }

    private fun renderSize(pageWidthPoints: Int, pageHeightPoints: Int): Pair<Int, Int> {
        require(pageWidthPoints > 0 && pageHeightPoints > 0) { tr(R.string.x_pdf_bad_size) }
        val width = pageWidthPoints.toFloat()
        val height = pageHeightPoints.toFloat()
        val areaScale = sqrt(MAX_RENDER_PIXELS.toDouble() / (width * height)).toFloat()
        val sideScale = MAX_RENDER_SIDE / maxOf(width, height)
        val scale = min(TARGET_DPI / 72f, min(areaScale, sideScale))
        return (width * scale).roundToInt().coerceAtLeast(1) to
            (height * scale).roundToInt().coerceAtLeast(1)
    }
}
