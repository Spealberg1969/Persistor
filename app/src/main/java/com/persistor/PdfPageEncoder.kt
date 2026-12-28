package com.persistor

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import java.io.File
import kotlin.math.roundToInt

/** Encodes a prepared bitmap as a one-bit CCITT Group 4 PDF page. */
internal object PdfPageEncoder {
    private const val BW_LOG_TAG = "PersistorBwPdf"

    fun encodeBwPage(
        context: Context,
        source: Bitmap,
        settings: PdfCaptureSettings,
        outputFile: File,
        logFile: File? = null,
    ): PdfCcittPage {
        require(settings.style == PdfStyleMode.BW_G4) {
            "PDF_STYLE_UNSUPPORTED"
        }
        val openCvAvailable = OpenCvRuntime.ensureLoaded()
        val maxLongEdge = BW_PDF_LONG_EDGE
        var sizeLimited: Bitmap? = null
        var cleaned: Bitmap? = null
        val downscaleStarted = SystemClock.elapsedRealtime()
        var working = scaleToLongEdge(source, maxLongEdge).also {
            if (it !== source) sizeLimited = it
        }
        val downscaleMs = SystemClock.elapsedRealtime() - downscaleStarted
        var paperCleanupMs = 0L
        var paperCleanupStatus = "disabled"

        try {
            if (settings.cleanupPaper) {
                if (openCvAvailable) {
                    val cleanupStarted = SystemClock.elapsedRealtime()
                    cleaned = DocumentPaperCleanup.clean(working)
                    paperCleanupMs = SystemClock.elapsedRealtime() - cleanupStarted
                    paperCleanupStatus = "cleaned"
                    sizeLimited?.recycle()
                    sizeLimited = null
                    working = requireNotNull(cleaned)
                } else {
                    paperCleanupStatus = "skipped-opencv-unavailable"
                    Log.w(BW_LOG_TAG, "paperCleanup=skipped; OpenCV unavailable, using Kotlin fallback")
                }
            }

            val width = working.width
            val height = working.height
            val binarizeStarted = SystemClock.elapsedRealtime()
            val mask = BwDocumentBinarizer.thresholdMask(working, openCvAvailable)
            val binarizeMs = SystemClock.elapsedRealtime() - binarizeStarted
            val packStarted = SystemClock.elapsedRealtime()
            val packed = BwDocumentBinarizer.packWhiteMask(mask, width, height)
            val packMs = SystemClock.elapsedRealtime() - packStarted
            val encodeStarted = SystemClock.elapsedRealtime()
            val encoded = CcittGroup4Encoder.encode(packed, width, height)
            val encodeMs = SystemClock.elapsedRealtime() - encodeStarted
            val totalMs = downscaleMs + paperCleanupMs + binarizeMs + packMs + encodeMs
            val diagnostic =
                "${width}x$height OpenCV loaded=$openCvAvailable " +
                    "backend=${if (openCvAvailable) "OpenCV-Otsu" else "Kotlin-Otsu"} " +
                    "downscale=${downscaleMs}ms paperCleanup=$paperCleanupStatus/${paperCleanupMs}ms " +
                    "binarize=${binarizeMs}ms pack=${packMs}ms ccittG4=${encodeMs}ms total=${totalMs}ms"
            Log.i(BW_LOG_TAG, diagnostic)
            AppLogStore.append(logFile, "INFO", context.getString(R.string.camera_log_bw_pdf_diagnostic, diagnostic))

            outputFile.parentFile?.mkdirs()
            outputFile.writeBytes(encoded)
            return PdfCcittPage(outputFile, width, height)
        } finally {
            cleaned?.takeIf { !it.isRecycled }?.recycle()
            sizeLimited?.takeIf { !it.isRecycled }?.recycle()
        }
    }

    private fun scaleToLongEdge(source: Bitmap, maxLongEdge: Int): Bitmap {
        val longEdge = maxOf(source.width, source.height)
        if (longEdge <= maxLongEdge) return source
        val scale = maxLongEdge.toDouble() / longEdge
        val width = (source.width * scale).roundToInt().coerceAtLeast(1)
        val height = (source.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, width, height, true)
    }

}
