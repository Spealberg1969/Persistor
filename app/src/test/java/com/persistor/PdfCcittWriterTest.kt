package com.persistor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

class PdfCcittWriterTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun writesAndRendersGroup4WithBlackIsZeroAndWhiteIsOne() {
        val width = 137
        val height = 97
        val rowBytes = (width + 7) / 8
        val packedWhitePixels = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (!isBlackFixturePixel(x, y)) {
                    val index = y * rowBytes + x / 8
                    packedWhitePixels[index] =
                        (packedWhitePixels[index].toInt() or (1 shl (7 - x % 8))).toByte()
                }
            }
        }

        val g4File = File(temporaryFolder.root, "page.g4").apply {
            writeBytes(CcittGroup4Encoder.encode(packedWhitePixels, width, height))
        }
        val jpegFile = File(temporaryFolder.root, "jpeg-page.jpg")
        javaClass.getResourceAsStream("/pdf-page-portrait.jpg")!!.use { input ->
            jpegFile.outputStream().use { output -> input.copyTo(output) }
        }
        val pdfFile = File(temporaryFolder.root, "ccitt.pdf")
        PdfDocumentWriter.writeMixed(
            listOf(
                PdfCcittPage(
                    file = g4File,
                    width = width,
                    height = height,
                    pageWidthPoints = width.toFloat(),
                    pageHeightPoints = height.toFloat(),
                    marginPoints = 0f,
                ),
                PdfJpegPage(
                    file = jpegFile,
                    width = 40,
                    height = 60,
                    pageWidthPoints = 40f,
                    pageHeightPoints = 60f,
                    marginPoints = 0f,
                ),
            ),
            pdfFile,
        )

        val pdf = pdfFile.readBytes().toString(StandardCharsets.ISO_8859_1)
        assertTrue(pdf.contains("/Filter /CCITTFaxDecode"))
        assertTrue(pdf.contains("/K -1 /Columns $width /Rows $height /BlackIs1 false"))
        val pdfInfo = runPdfInfo(pdfFile)
        if (pdfInfo != null) {
            assertEquals(0, pdfInfo.first)
            assertTrue(pdfInfo.second, Regex("(?m)^Pages:\\s+2$").containsMatchIn(pdfInfo.second))
        }

        val prefix = File(temporaryFolder.root, "rendered")
        val render = runPdfToPbm(pdfFile, prefix) ?: return
        assertEquals(0, render.first)
        val (renderedWidth, renderedHeight, pixels) = readPbm(File("${prefix.path}.pbm"))
        assertEquals(width * 4, renderedWidth)
        assertEquals(height * 4, renderedHeight)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val renderedIsBlack = pbmIsBlack(pixels, renderedWidth, x * 4 + 2, y * 4 + 2)
                assertEquals(
                    "pixel ($x, $y)",
                    isBlackFixturePixel(x, y),
                    renderedIsBlack,
                )
            }
        }
    }

    @Test
    fun encodesRunsLongerThanTheMakeupCodeRange() {
        val width = 3001
        val packedWhitePixels = ByteArray((width + 7) / 8)
        for (x in 0 until width) {
            if (x !in 2..2998) {
                val index = x / 8
                packedWhitePixels[index] =
                    (packedWhitePixels[index].toInt() or (1 shl (7 - x % 8))).toByte()
            }
        }
        val g4File = File(temporaryFolder.root, "long-run.g4").apply {
            writeBytes(CcittGroup4Encoder.encode(packedWhitePixels, width, 1))
        }
        val pdfFile = File(temporaryFolder.root, "long-run.pdf")
        PdfDocumentWriter.writeMixed(
            listOf(PdfCcittPage(g4File, width, 1, width.toFloat(), 1f, 0f)),
            pdfFile,
        )
        val prefix = File(temporaryFolder.root, "long-run-render")
        runPdfToPbm(pdfFile, prefix) ?: return
        val (renderedWidth, renderedHeight, pixels) = readPbm(File("${prefix.path}.pbm"))
        assertEquals(width * 4, renderedWidth)
        assertEquals(4, renderedHeight)
        for (x in 0 until width) {
            assertEquals(
                "pixel ($x, 0)",
                x in 2..2998,
                pbmIsBlack(pixels, renderedWidth, x * 4 + 2, 2),
            )
        }
    }

    private fun runPdfInfo(pdf: File): Pair<Int, String>? {
        val process = try {
            ProcessBuilder("pdfinfo", pdf.absolutePath).redirectErrorStream(true).start()
        } catch (_: IOException) {
            return null
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to output
    }

    private fun runPdfToPbm(pdf: File, prefix: File): Pair<Int, String>? {
        val process = try {
            ProcessBuilder(
                "pdftoppm",
                "-r",
                "288",
                "-mono",
                "-singlefile",
                pdf.absolutePath,
                prefix.absolutePath,
            ).redirectErrorStream(true).start()
        } catch (_: IOException) {
            return null
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to output
    }

    private fun readPbm(file: File): Triple<Int, Int, ByteArray> {
        val data = file.readBytes()
        var position = 0
        fun token(): String {
            while (position < data.size) {
                when (data[position].toInt().toChar()) {
                    ' ', '\t', '\r', '\n' -> position++
                    '#' -> while (position < data.size && data[position].toInt().toChar() !in "\r\n") position++
                    else -> break
                }
            }
            val start = position
            while (position < data.size && data[position].toInt().toChar() !in " \t\r\n") position++
            return String(data, start, position - start, StandardCharsets.US_ASCII)
        }

        assertEquals("P4", token())
        val width = token().toInt()
        val height = token().toInt()
        if (data[position].toInt().toChar() == '\r' && position + 1 < data.size &&
            data[position + 1].toInt().toChar() == '\n'
        ) {
            position += 2
        } else {
            position++
        }
        val pixels = data.copyOfRange(position, data.size)
        assertEquals(((width + 7) / 8) * height, pixels.size)
        return Triple(width, height, pixels)
    }

    private fun pbmIsBlack(pixels: ByteArray, width: Int, x: Int, y: Int): Boolean {
        val offset = y * ((width + 7) / 8) + x / 8
        return ((pixels[offset].toInt() ushr (7 - x % 8)) and 1) != 0
    }

    private fun isBlackFixturePixel(x: Int, y: Int): Boolean {
        val frame = (x in 3..5 || x in 131..133) && y in 4..92 ||
            (y in 4..6 || y in 90..92) && x in 3..133
        val textBars = (y in 13..16 || y in 22..25 || y in 31..34) &&
            (x in 13..15 || x in 19..37 || x in 41..43 || x in 49..65 || x in 73..75)
        val diagonal = (x - (y * 2 + 11)).let { it in -1..1 } && y in 10..75
        val dots = x % 17 == 0 && y % 13 == 0
        val texturedMarks = (x * 37 + y * 71 + x * y * 13) % 97 < 12
        return frame || textBars || diagonal || dots || texturedMarks
    }
}
