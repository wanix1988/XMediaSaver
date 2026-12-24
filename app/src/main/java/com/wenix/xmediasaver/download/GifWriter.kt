package com.wenix.xmediasaver.download

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.OutputStream

internal class GifWriter(private val output: OutputStream) {

    fun start(width: Int, height: Int) {
        require(width in 1..0xffff && height in 1..0xffff) { "GIF 尺寸超出支持范围" }
        output.write("GIF89a".toByteArray(Charsets.US_ASCII))
        writeShort(width)
        writeShort(height)
        output.write(0xf7)
        output.write(0)
        output.write(0)
        writePalette()
        output.write(
            byteArrayOf(
                0x21, 0xff.toByte(), 0x0b, 'N'.code.toByte(), 'E'.code.toByte(),
                'T'.code.toByte(), 'S'.code.toByte(), 'C'.code.toByte(), 'A'.code.toByte(),
                'P'.code.toByte(), 'E'.code.toByte(), '2'.code.toByte(), '.'.code.toByte(),
                '0'.code.toByte(), 0x03, 0x01, 0x00, 0x00, 0x00,
            ),
        )
    }

    fun addFrame(bitmap: Bitmap, delayMs: Int) {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val indexed = ByteArray(pixels.size) { index ->
            val color = pixels[index]
            (
                (color ushr 16 and 0xe0) or
                    (color ushr 11 and 0x1c) or
                    (color ushr 6 and 0x03)
                ).toByte()
        }

        output.write(byteArrayOf(0x21, 0xf9.toByte(), 0x04, 0x04))
        writeShort((delayMs / 10).coerceIn(2, 0xffff))
        output.write(byteArrayOf(0x00, 0x00))
        output.write(0x2c)
        writeShort(0)
        writeShort(0)
        writeShort(width)
        writeShort(height)
        output.write(0)
        output.write(8)

        val compressed = encodeLzw(indexed)
        var offset = 0
        while (offset < compressed.size) {
            val size = minOf(255, compressed.size - offset)
            output.write(size)
            output.write(compressed, offset, size)
            offset += size
        }
        output.write(0)
    }

    fun finish() {
        output.write(0x3b)
        output.flush()
    }

    private fun encodeLzw(indices: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        val bits = GifBitWriter(output)
        val clearCode = 256
        val endCode = 257
        var codeSize = 9
        var nextCode = 258
        var dictionary = HashMap<Int, Int>(4096)
        bits.write(clearCode, codeSize)

        if (indices.isNotEmpty()) {
            var prefix = indices[0].toInt() and 0xff
            for (index in 1 until indices.size) {
                val value = indices[index].toInt() and 0xff
                val key = (prefix shl 8) or value
                val existing = dictionary[key]
                if (existing != null) {
                    prefix = existing
                    continue
                }

                bits.write(prefix, codeSize)
                if (nextCode < 4096) {
                    dictionary[key] = nextCode++
                    if (nextCode == (1 shl codeSize) && codeSize < 12) codeSize++
                } else {
                    bits.write(clearCode, codeSize)
                    dictionary = HashMap(4096)
                    codeSize = 9
                    nextCode = 258
                }
                prefix = value
            }
            bits.write(prefix, codeSize)
        }
        bits.write(endCode, codeSize)
        bits.finish()
        return output.toByteArray()
    }

    private fun writePalette() {
        repeat(256) { index ->
            val red = (index ushr 5 and 0x07) * 255 / 7
            val green = (index ushr 2 and 0x07) * 255 / 7
            val blue = (index and 0x03) * 255 / 3
            output.write(red)
            output.write(green)
            output.write(blue)
        }
    }

    private fun writeShort(value: Int) {
        output.write(value and 0xff)
        output.write(value ushr 8 and 0xff)
    }

    private class GifBitWriter(private val output: OutputStream) {
        private var bits = 0
        private var bitCount = 0

        fun write(code: Int, size: Int) {
            bits = bits or (code shl bitCount)
            bitCount += size
            while (bitCount >= 8) {
                output.write(bits and 0xff)
                bits = bits ushr 8
                bitCount -= 8
            }
        }

        fun finish() {
            if (bitCount > 0) output.write(bits and 0xff)
        }
    }
}
