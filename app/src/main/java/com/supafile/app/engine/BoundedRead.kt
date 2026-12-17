package com.supafile.app.engine

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.Reader

/** Reads a complete small entry or returns null, without trusting its reported size. */
internal object BoundedRead {
    fun bytes(input: InputStream, maxBytes: Int): ByteArray? {
        require(maxBytes >= 0)
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            if (n == 0) continue
            if (n > maxBytes - total) return null
            out.write(buffer, 0, n)
            total += n
        }
    }

    fun text(reader: Reader, maxChars: Int): String? {
        require(maxChars >= 0)
        val out = StringBuilder(minOf(maxChars, 16 * 1024))
        val buffer = CharArray(8 * 1024)
        while (true) {
            val n = reader.read(buffer)
            if (n < 0) return out.toString()
            if (n == 0) continue
            if (n > maxChars - out.length) return null
            out.append(buffer, 0, n)
        }
    }
}
