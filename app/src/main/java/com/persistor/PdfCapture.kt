package com.persistor

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CameraOutputMode {
    PHOTO,
    PDF_SINGLE_PAGE,
    PDF_MULTI_PAGE;

    val isPdf: Boolean get() = this != PHOTO
}

enum class PdfStyleMode(val key: String) {
    BW_G4("bw_g4");

    companion object {
        fun fromKey(key: String?): PdfStyleMode =
            entries.firstOrNull { it.key == key } ?: BW_G4
    }
}

internal const val BW_PDF_LONG_EDGE = 1200

internal fun bwPdfLongEdgeLimit(configuredLongEdge: Int): Int =
    minOf(configuredLongEdge.coerceAtLeast(1), BW_PDF_LONG_EDGE)

data class PdfCaptureSettings(
    val style: PdfStyleMode = PdfStyleMode.BW_G4,
    val cleanupPaper: Boolean = true,
)

/** Writes a generated PDF to the user-selected SAF tree and returns its display name and URI. */
internal fun savePdfToTree(context: Context, treeUri: Uri, sourcePdf: File): Pair<String, Uri> {
    val folder = DocumentFile.fromTreeUri(context, treeUri)
        ?: error(context.getString(R.string.camera_pdf_folder_open_failed))
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    var name = "Persistor_$stamp.pdf"
    var suffix = 2
    while (folder.findFile(name) != null) {
        name = "Persistor_${stamp}_$suffix.pdf"
        suffix++
    }
    val destination = folder.createFile("application/pdf", name)
        ?: error(context.getString(R.string.camera_pdf_create_failed))
    try {
        val output = context.contentResolver.openOutputStream(destination.uri, "w")
            ?: error(context.getString(R.string.camera_pdf_file_open_failed))
        sourcePdf.inputStream().buffered().use { input ->
            output.buffered().use { stream -> input.copyTo(stream) }
        }
    } catch (error: Throwable) {
        destination.delete()
        throw error
    }
    return (destination.name ?: name) to destination.uri
}
