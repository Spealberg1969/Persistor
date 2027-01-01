package com.persistor

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.min

internal data class PdfJpegPage(
    val file: File,
    val width: Int,
    val height: Int,
    val pageWidthPoints: Float? = null,
    val pageHeightPoints: Float? = null,
    val marginPoints: Float? = null,
)

internal data class PdfCcittPage(
    val file: File,
    val width: Int,
    val height: Int,
    val pageWidthPoints: Float? = null,
    val pageHeightPoints: Float? = null,
    val marginPoints: Float? = null,
)

/** Minimal standards-based PDF writer; JPEG and CCITT image streams are written without re-encoding. */
internal object PdfDocumentWriter {
    private const val A4_PORTRAIT_WIDTH = 595.276f
    private const val A4_PORTRAIT_HEIGHT = 841.890f
    private const val PAGE_MARGIN = 18f

    private data class PageSpec(
        val file: File,
        val width: Int,
        val height: Int,
        val pageWidthPoints: Float?,
        val pageHeightPoints: Float?,
        val marginPoints: Float?,
        val isCcitt: Boolean,
    )

    fun write(pages: List<PdfJpegPage>, destination: File) =
        writeMixed(pages, destination)

    fun writeMixed(pages: List<Any>, destination: File) {
        require(pages.isNotEmpty()) { "PDF must contain at least one page" }
        val pageSpecs = pages.map { page ->
            val spec = when (page) {
                is PdfJpegPage -> PageSpec(
                    page.file,
                    page.width,
                    page.height,
                    page.pageWidthPoints,
                    page.pageHeightPoints,
                    page.marginPoints,
                    isCcitt = false,
                )
                is PdfCcittPage -> PageSpec(
                    page.file,
                    page.width,
                    page.height,
                    page.pageWidthPoints,
                    page.pageHeightPoints,
                    page.marginPoints,
                    isCcitt = true,
                )
                else -> throw IllegalArgumentException("Unsupported PDF page type: ${page.javaClass.name}")
            }
            require(spec.width > 0 && spec.height > 0) { "Invalid image page dimensions" }
            require((spec.pageWidthPoints == null) == (spec.pageHeightPoints == null)) {
                "Both PDF page dimensions must be specified together"
            }
            require(spec.pageWidthPoints == null || spec.pageWidthPoints.isFinite() && spec.pageWidthPoints > 0f) {
                "Invalid PDF page width"
            }
            require(spec.pageHeightPoints == null || spec.pageHeightPoints.isFinite() && spec.pageHeightPoints > 0f) {
                "Invalid PDF page height"
            }
            require(spec.marginPoints == null || spec.marginPoints.isFinite() && spec.marginPoints >= 0f) {
                "Invalid PDF page margin"
            }
            require(spec.file.isFile && spec.file.length() >= if (spec.isCcitt) 3L else 4L) {
                if (spec.isCcitt) "CCITT page file is missing or empty" else "JPEG page file is missing or empty"
            }
            if (spec.isCcitt) {
                RandomAccessFile(spec.file, "r").use { input ->
                    val tail = ByteArray(min(4L, input.length()).toInt())
                    input.seek(input.length() - tail.size)
                    input.readFully(tail)
                    require(CcittGroup4Encoder.hasEndOfFacsimileBlock(tail)) {
                        "CCITT page data is missing its end-of-facsimile-block marker"
                    }
                }
            } else {
                RandomAccessFile(spec.file, "r").use { jpeg ->
                    require(jpeg.readUnsignedByte() == 0xFF && jpeg.readUnsignedByte() == 0xD8) {
                        "Page data is not a JPEG image"
                    }
                }
            }
            spec
        }

        destination.parentFile?.mkdirs()
        RandomAccessFile(destination, "rw").use { output ->
            output.setLength(0L)
            writeBytes(output, "%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n".toByteArray(StandardCharsets.ISO_8859_1))
            val objectCount = 2 + pageSpecs.size * 3
            val offsets = LongArray(objectCount + 1)

            fun beginObject(id: Int) {
                offsets[id] = output.filePointer
                writeAscii(output, "${id} 0 obj\n")
            }
            fun endObject() = writeAscii(output, "endobj\n")

            beginObject(1)
            writeAscii(output, "<< /Type /Catalog /Pages 2 0 R >>\n")
            endObject()

            val pageRefs = pageSpecs.indices.joinToString(" ") { "${3 + it * 3} 0 R" }
            beginObject(2)
            writeAscii(output, "<< /Type /Pages /Kids [${pageRefs}] /Count ${pageSpecs.size} >>\n")
            endObject()

            pageSpecs.forEachIndexed { index, page ->
                val pageObject = 3 + index * 3
                val contentObject = pageObject + 1
                val imageObject = pageObject + 2
                val portrait = page.height >= page.width
                val pageWidth = page.pageWidthPoints ?: if (portrait) A4_PORTRAIT_WIDTH else A4_PORTRAIT_HEIGHT
                val pageHeight = page.pageHeightPoints ?: if (portrait) A4_PORTRAIT_HEIGHT else A4_PORTRAIT_WIDTH
                val margin = page.marginPoints ?: if (page.pageWidthPoints == null) PAGE_MARGIN else 0f
                require(margin * 2f < min(pageWidth, pageHeight)) { "PDF page margin is too large" }
                val scale = min(
                    (pageWidth - margin * 2f) / page.width,
                    (pageHeight - margin * 2f) / page.height,
                )
                val drawWidth = page.width * scale
                val drawHeight = page.height * scale
                val drawX = margin + (pageWidth - margin * 2f - drawWidth) / 2f
                val drawY = margin + (pageHeight - margin * 2f - drawHeight) / 2f
                val content = String.format(
                    Locale.US,
                    "q\n%.4f 0 0 %.4f %.4f %.4f cm\n/Im0 Do\nQ\n",
                    drawWidth,
                    drawHeight,
                    drawX,
                    drawY,
                ).toByteArray(StandardCharsets.US_ASCII)

                beginObject(pageObject)
                writeAscii(
                    output,
                    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${number(pageWidth)} ${number(pageHeight)}] /Resources << /XObject << /Im0 ${imageObject} 0 R >> >> /Contents ${contentObject} 0 R >>\n",
                )
                endObject()

                beginObject(contentObject)
                writeAscii(output, "<< /Length ${content.size} >>\nstream\n")
                writeBytes(output, content)
                writeAscii(output, "endstream\n")
                endObject()

                beginObject(imageObject)
                val imageDictionary = if (page.isCcitt) {
                    "<< /Type /XObject /Subtype /Image /Width ${page.width} /Height ${page.height} /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /CCITTFaxDecode /DecodeParms << /K -1 /Columns ${page.width} /Rows ${page.height} /BlackIs1 false >> /Length ${page.file.length()} >>\nstream\n"
                } else {
                    "<< /Type /XObject /Subtype /Image /Width ${page.width} /Height ${page.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${page.file.length()} >>\nstream\n"
                }
                writeAscii(output, imageDictionary)
                page.file.inputStream().buffered().use { input -> input.copyTo(RandomAccessFileOutputStream(output)) }
                writeAscii(output, "\nendstream\n")
                endObject()
            }

            val xrefOffset = output.filePointer
            writeAscii(output, "xref\n0 ${objectCount + 1}\n0000000000 65535 f \n")
            for (id in 1..objectCount) {
                writeAscii(output, String.format(Locale.US, "%010d 00000 n \n", offsets[id]))
            }
            writeAscii(
                output,
                "trailer\n<< /Size ${objectCount + 1} /Root 1 0 R >>\nstartxref\n${xrefOffset}\n%%EOF\n",
            )
        }
        require(destination.length() > 0L) { "PDF output is empty" }
    }

    private fun number(value: Float): String = String.format(Locale.US, "%.3f", value)

    private fun writeAscii(file: RandomAccessFile, text: String) =
        writeBytes(file, text.toByteArray(StandardCharsets.US_ASCII))

    private fun writeBytes(file: RandomAccessFile, bytes: ByteArray) = file.write(bytes)

    /** Lets InputStream.copyTo write to RandomAccessFile without buffering the whole JPEG in memory. */
    private class RandomAccessFileOutputStream(private val file: RandomAccessFile) : java.io.OutputStream() {
        override fun write(value: Int) = file.write(value)
        override fun write(buffer: ByteArray, offset: Int, length: Int) = file.write(buffer, offset, length)
    }
}
