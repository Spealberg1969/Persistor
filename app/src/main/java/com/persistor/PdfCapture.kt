package com.persistor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CameraOutputMode(val titleRes: Int) {
    PHOTO(R.string.camera_mode_photo),
    PDF_SINGLE_PAGE(R.string.camera_mode_pdf_single),
    PDF_MULTI_PAGE(R.string.camera_mode_pdf_multi);

    val title: String get() = tr(titleRes)


    val isPdf: Boolean get() = this != PHOTO
}

enum class PdfStyleMode(val key: String, val titleRes: Int) {
    BW_G4("bw_g4", R.string.camera_bw_g4_label);

    val title: String get() = tr(titleRes)


    companion object {
        fun fromKey(key: String?): PdfStyleMode =
            entries.firstOrNull { it.key == key } ?: BW_G4
    }
}

internal const val BW_PDF_LONG_EDGE = 1800
internal const val BW_PDF_MIN_LONG_EDGE = 1200
internal const val BW_PDF_MAX_LONG_EDGE = 2400

enum class BwPdfResolutionProfile(
    val key: String,
    val titleRes: Int,
    val maxLongEdge: Int,
) {
    SCREEN("screen", R.string.camera_profile_screen_short, 1200),
    STANDARD("standard", R.string.camera_profile_standard_short, 1800),
    PRINT("print", R.string.camera_profile_print_short, 2400);

    val title: String get() = tr(titleRes)


    companion object {
        fun fromKey(key: String?): BwPdfResolutionProfile =
            entries.firstOrNull { it.key == key } ?: STANDARD

        fun fromDocumentProfile(profile: DocumentCaptureProfile): BwPdfResolutionProfile = when (profile) {
            DocumentCaptureProfile.SCREEN -> SCREEN
            DocumentCaptureProfile.STANDARD -> STANDARD
            DocumentCaptureProfile.PRINT -> PRINT
        }
    }
}

internal fun bwPdfLongEdgeLimit(configuredLongEdge: Int): Int =
    configuredLongEdge.coerceIn(BW_PDF_MIN_LONG_EDGE, BW_PDF_MAX_LONG_EDGE)

data class BwPdfResolutionSettings(
    val autoResolution: Boolean = true,
    val profile: BwPdfResolutionProfile = BwPdfResolutionProfile.STANDARD,
)

data class PdfCaptureSettings(
    val style: PdfStyleMode = PdfStyleMode.BW_G4,
    val cleanupPaper: Boolean = true,
    val maxLongEdge: Int = BW_PDF_LONG_EDGE,
)

internal enum class PdfJpegCodec(val title: String) {
    ANDROID_JPEG("Android JPEG"),
    MOZJPEG("MozJPEG");

}

/** Produces upright, ordinary JPEG streams for PDF DCTDecode image objects. */
internal object PdfPageCompressor {
    fun encode(
        sourceJpeg: ByteArray,
        outputFile: File,
        codec: PdfJpegCodec,
        quality: Int,
    ): PdfJpegPage {
        require(quality in 60..100) { "PDF JPEG quality must be between 60 and 100" }
        val orientation = ExifInterface(ByteArrayInputStream(sourceJpeg)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
        val decoded = BitmapFactory.decodeByteArray(
            sourceJpeg,
            0,
            sourceJpeg.size,
            BitmapFactory.Options().apply { inMutable = true },
        ) ?: error(tr(R.string.x_pdf_decode))
        var oriented: Bitmap? = null
        try {
            oriented = decoded.applyExifOrientation(orientation)
            val bitmap = requireNotNull(oriented)
            val encoded = encodeBitmap(bitmap, codec, quality)
            require(encoded.size >= 4 && encoded[0] == 0xFF.toByte() && encoded[1] == 0xD8.toByte()) {
                tr(R.string.x_pdf_codec)
            }
            outputFile.parentFile?.mkdirs()
            outputFile.writeBytes(encoded)
            return PdfJpegPage(outputFile, bitmap.width, bitmap.height)
        } finally {
            oriented?.takeIf { it !== decoded && !it.isRecycled }?.recycle()
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    fun encodeBitmap(bitmap: Bitmap, codec: PdfJpegCodec, quality: Int): ByteArray {
        require(quality in 1..100) { "JPEG quality must be between 1 and 100" }
        return when (codec) {
            PdfJpegCodec.ANDROID_JPEG -> ByteArrayOutputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)) {
                    tr(R.string.x_pdf_page_jpeg)
                }
                stream.toByteArray()
            }
            PdfJpegCodec.MOZJPEG ->
                NativeImageEncoder.encodeMozJpeg(bitmap, quality, progressive = false, chroma444 = false)
        }
    }
}

/** Writes a generated PDF to the user-selected SAF tree and returns its display name and URI. */
internal fun savePdfToTree(context: Context, treeUri: Uri, sourcePdf: File): Pair<String, Uri> {
    val folder = DocumentFile.fromTreeUri(context, treeUri) ?: error(tr(R.string.camera_pdf_folder_open_failed))
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    var name = "Persistor_${stamp}.pdf"
    var suffix = 2
    while (folder.findFile(name) != null) {
        name = "Persistor_${stamp}_${suffix}.pdf"
        suffix++
    }
    val destination = folder.createFile("application/pdf", name) ?: error(tr(R.string.camera_pdf_create_failed))
    try {
        val output = context.contentResolver.openOutputStream(destination.uri, "w")
            ?: error(tr(R.string.camera_pdf_file_open_failed))
        sourcePdf.inputStream().buffered().use { input ->
            output.buffered().use { stream -> input.copyTo(stream) }
        }
    } catch (error: Throwable) {
        destination.delete()
        throw error
    }
    return (destination.name ?: name) to destination.uri
}
