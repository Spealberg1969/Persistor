package com.persistor

import java.io.ByteArrayOutputStream

/** Encodes one-bit rows as a T.6 (CCITT Group 4) stream. Input samples use 1 for white and 0 for black. */
internal object CcittGroup4Encoder {
    fun encode(packedWhitePixels: ByteArray, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0) { "CCITT image dimensions must be positive" }
        val rowBytesLong = (width.toLong() + 7L) / 8L
        val expectedBytes = rowBytesLong * height
        require(expectedBytes <= Int.MAX_VALUE && packedWhitePixels.size == expectedBytes.toInt()) {
            "Packed image data does not match its dimensions"
        }

        val writer = BitWriter()
        var referenceTransitions = IntArray(width)
        var currentTransitions = IntArray(width)
        var referenceCount = 0
        for (y in 0 until height) {
            val currentCount = transitionsForRow(
                packedWhitePixels,
                width,
                rowBytesLong.toInt(),
                y,
                currentTransitions,
            )
            encodeRow(currentTransitions, currentCount, referenceTransitions, referenceCount, width, writer)
            val previousReference = referenceTransitions
            referenceTransitions = currentTransitions
            currentTransitions = previousReference
            referenceCount = currentCount
        }
        writer.write(1, 12)
        writer.write(1, 12)
        return writer.toByteArray()
    }

    internal fun hasEndOfFacsimileBlock(suffix: ByteArray): Boolean {
        val totalBits = suffix.size * 8
        for (paddingBits in 0..7) {
            val markerStart = totalBits - paddingBits - 24
            if (markerStart < 0) continue
            var paddingIsZero = true
            for (bit in totalBits - paddingBits until totalBits) {
                if (bitAt(suffix, bit) != 0) {
                    paddingIsZero = false
                    break
                }
            }
            if (!paddingIsZero) continue
            var markerMatches = true
            for (offset in 0 until 24) {
                val expected = if (offset == 11 || offset == 23) 1 else 0
                if (bitAt(suffix, markerStart + offset) != expected) {
                    markerMatches = false
                    break
                }
            }
            if (markerMatches) return true
        }
        return false
    }

    private fun bitAt(bytes: ByteArray, bit: Int): Int =
        ((bytes[bit / 8].toInt() and 0xff) ushr (7 - bit % 8)) and 1

    private fun transitionsForRow(
        pixels: ByteArray,
        width: Int,
        rowBytes: Int,
        y: Int,
        transitions: IntArray,
    ): Int {
        var count = 0
        var previousBlack = false
        val rowOffset = y * rowBytes
        for (x in 0 until width) {
            val packed = pixels[rowOffset + x / 8].toInt() and 0xff
            val isWhite = ((packed ushr (7 - x % 8)) and 1) != 0
            val isBlack = !isWhite
            if (isBlack != previousBlack) {
                transitions[count++] = x
                previousBlack = isBlack
            }
        }
        return count
    }

    private fun encodeRow(
        current: IntArray,
        currentCount: Int,
        reference: IntArray,
        referenceCount: Int,
        width: Int,
        writer: BitWriter,
    ) {
        var a0 = 0
        var codingBlack = false
        var includeAtA0 = true
        while (a0 < width) {
            val a1Index = findTransition(current, currentCount, a0, includeAtA0)
            val a1 = if (a1Index >= 0) current[a1Index] else width
            val a2 = if (a1Index >= 0 && a1Index + 1 < currentCount) current[a1Index + 1] else width
            val referencePair = referencePair(
                reference,
                referenceCount,
                a0,
                codingBlack,
                includeAtA0,
                width,
            )
            val b1 = (referencePair ushr 32).toInt()
            val b2 = referencePair.toInt()

            if (b2 < a1) {
                writer.write(0b0001, 4)
                a0 = b2
            } else {
                val delta = a1 - b1
                when (delta) {
                    0 -> {
                        writer.write(0b1, 1)
                        a0 = a1
                        codingBlack = !codingBlack
                    }
                    1 -> {
                        writer.write(0b011, 3)
                        a0 = a1
                        codingBlack = !codingBlack
                    }
                    -1 -> {
                        writer.write(0b010, 3)
                        a0 = a1
                        codingBlack = !codingBlack
                    }
                    2 -> {
                        writer.write(0b000011, 6)
                        a0 = a1
                        codingBlack = !codingBlack
                    }
                    -2 -> {
                        writer.write(0b000010, 6)
                        a0 = a1
                        codingBlack = !codingBlack
                    }
                    3 -> {
                        writer.write(0b0000011, 7)
                        a0 = a1
                        codingBlack = !codingBlack
                    }
                    -3 -> {
                        writer.write(0b0000010, 7)
                        a0 = a1
                        codingBlack = !codingBlack
                    }
                    else -> {
                        writer.write(0b001, 3)
                        writeRunLength(writer, a1 - a0, codingBlack)
                        writeRunLength(writer, a2 - a1, !codingBlack)
                        a0 = a2
                    }
                }
            }
            includeAtA0 = false
        }
    }

    private fun findTransition(
        transitions: IntArray,
        count: Int,
        a0: Int,
        includeAtA0: Boolean,
    ): Int {
        val minimum = a0 + if (includeAtA0) 0 else 1
        var low = 0
        var high = count
        while (low < high) {
            val middle = (low + high) ushr 1
            if (transitions[middle] < minimum) low = middle + 1 else high = middle
        }
        return if (low < count) low else -1
    }

    private fun referencePair(
        transitions: IntArray,
        count: Int,
        a0: Int,
        codingBlack: Boolean,
        includeAtA0: Boolean,
        width: Int,
    ): Long {
        val minimum = a0 + if (includeAtA0) 0 else 1
        var low = 0
        var high = count
        while (low < high) {
            val middle = (low + high) ushr 1
            if (transitions[middle] < minimum) low = middle + 1 else high = middle
        }
        val requiredParity = if (codingBlack) 1 else 0
        if (low < count && (low and 1) != requiredParity) low++
        val b1 = if (low < count) transitions[low] else width
        val b2 = if (low + 1 < count) transitions[low + 1] else width
        return (b1.toLong() shl 32) or (b2.toLong() and 0xffffffffL)
    }

    private fun writeRunLength(writer: BitWriter, runLength: Int, black: Boolean) {
        require(runLength >= 0) { "CCITT run length cannot be negative" }
        val makeupCodes = if (black) BLACK_MAKEUP else WHITE_MAKEUP
        val terminatingCodes = if (black) BLACK_TERMINATING else WHITE_TERMINATING
        var remaining = runLength
        while (remaining >= 64) {
            val makeupUnits = minOf(remaining / 64, makeupCodes.size)
            writer.write(makeupCodes[makeupUnits - 1])
            remaining -= makeupUnits * 64
        }
        writer.write(terminatingCodes[remaining])
    }

    private data class FaxCode(val bitLength: Int, val value: Int)

    private fun parseCodes(source: String): Array<FaxCode> =
        source.trim().split(Regex("\\s+")).map { token ->
            val separator = token.indexOf(':')
            FaxCode(
                bitLength = token.substring(0, separator).toInt(),
                value = token.substring(separator + 1).toInt(16),
            )
        }.toTypedArray()

    private val WHITE_TERMINATING = parseCodes(
        """
        8:35 6:7 4:7 4:8 4:b 4:c 4:e 4:f
        5:13 5:14 5:7 5:8 6:8 6:3 6:34 6:35
        6:2a 6:2b 7:27 7:c 7:8 7:17 7:3 7:4
        7:28 7:2b 7:13 7:24 7:18 8:2 8:3 8:1a
        8:1b 8:12 8:13 8:14 8:15 8:16 8:17 8:28
        8:29 8:2a 8:2b 8:2c 8:2d 8:4 8:5 8:a
        8:b 8:52 8:53 8:54 8:55 8:24 8:25 8:58
        8:59 8:5a 8:5b 8:4a 8:4b 8:32 8:33 8:34
        """,
    )

    private val BLACK_TERMINATING = parseCodes(
        """
        10:37 3:2 2:3 2:2 3:3 4:3 4:2 5:3
        6:5 6:4 7:4 7:5 7:7 8:4 8:7 9:18
        10:17 10:18 10:8 11:67 11:68 11:6c 11:37 11:28
        11:17 11:18 12:ca 12:cb 12:cc 12:cd 12:68 12:69
        12:6a 12:6b 12:d2 12:d3 12:d4 12:d5 12:d6 12:d7
        12:6c 12:6d 12:da 12:db 12:54 12:55 12:56 12:57
        12:64 12:65 12:52 12:53 12:24 12:37 12:38 12:27
        12:28 12:58 12:59 12:2b 12:2c 12:5a 12:66 12:67
        """,
    )

    private val WHITE_MAKEUP = parseCodes(
        """
        5:1b 5:12 6:17 7:37 8:36 8:37 8:64 8:65
        8:68 8:67 9:cc 9:cd 9:d2 9:d3 9:d4 9:d5
        9:d6 9:d7 9:d8 9:d9 9:da 9:db 9:98 9:99
        9:9a 6:18 9:9b 11:8 11:c 11:d 12:12 12:13
        12:14 12:15 12:16 12:17 12:1c 12:1d 12:1e 12:1f
        """,
    )

    private val BLACK_MAKEUP = parseCodes(
        """
        10:f 12:c8 12:c9 12:5b 12:33 12:34 12:35 13:6c
        13:6d 13:4a 13:4b 13:4c 13:4d 13:72 13:73 13:74
        13:75 13:76 13:77 13:52 13:53 13:54 13:55 13:5a
        13:5b 13:64 13:65 11:8 11:c 11:d 12:12 12:13
        12:14 12:15 12:16 12:17 12:1c 12:1d 12:1e 12:1f
        """,
    )

    private class BitWriter {
        private val bytes = ByteArrayOutputStream()
        private var pendingByte = 0
        private var pendingBits = 0

        fun write(code: FaxCode) = write(code.value, code.bitLength)

        fun write(value: Int, bitLength: Int) {
            for (shift in bitLength - 1 downTo 0) {
                pendingByte = (pendingByte shl 1) or ((value ushr shift) and 1)
                pendingBits++
                if (pendingBits == 8) {
                    bytes.write(pendingByte)
                    pendingByte = 0
                    pendingBits = 0
                }
            }
        }

        fun toByteArray(): ByteArray {
            if (pendingBits > 0) bytes.write(pendingByte shl (8 - pendingBits))
            return bytes.toByteArray()
        }
    }
}
