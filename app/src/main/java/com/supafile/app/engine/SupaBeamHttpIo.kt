package com.supafile.app.engine

import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * Low-level, zero-allocation-overhead HTTP/1.1 framing, query/header parsing, and JSON/random
 * utilities for SupaBeam. Combines small responses (`<= 64 KB`) into a single socket write so
 * `TCP_NODELAY` transmits headers + payload in one unfragmented kernel packet.
 */
internal object SupaBeamHttpIo {

    fun sendHtml(
        out: OutputStream,
        html: String,
        keepAlive: Boolean,
        extraHeaders: String = ""
    ) {
        sendBytes(
            out = out,
            code = 200,
            contentType = "text/html; charset=UTF-8",
            body = html.toByteArray(Charsets.UTF_8),
            keepAlive = keepAlive,
            extraHeaders = "Content-Security-Policy: default-src 'self' 'unsafe-inline' data: blob:; connect-src 'self'\r\nCache-Control: no-store\r\n$extraHeaders"
        )
    }

    fun sendJson(out: OutputStream, json: String, keepAlive: Boolean) {
        sendBytes(
            out = out,
            code = 200,
            contentType = "application/json; charset=UTF-8",
            body = json.toByteArray(Charsets.UTF_8),
            keepAlive = keepAlive,
            extraHeaders = "Cache-Control: no-store\r\n"
        )
    }

    fun sendText(out: OutputStream, code: Int, msg: String, keepAlive: Boolean) {
        sendBytes(out, code, "text/plain; charset=UTF-8", msg.toByteArray(Charsets.UTF_8), keepAlive)
    }

    fun sendBytes(
        out: OutputStream,
        code: Int,
        contentType: String,
        body: ByteArray,
        keepAlive: Boolean,
        extraHeaders: String = ""
    ) {
        val status = when (code) {
            200 -> "200 OK"
            202 -> "202 Accepted"
            204 -> "204 No Content"
            206 -> "206 Partial Content"
            304 -> "304 Not Modified"
            400 -> "400 Bad Request"
            401 -> "401 Unauthorized"
            403 -> "403 Forbidden"
            404 -> "404 Not Found"
            411 -> "411 Length Required"
            499 -> "499 Client Closed Request"
            507 -> "507 Insufficient Storage"
            else -> "$code Error"
        }
        val connHdr = if (keepAlive) "keep-alive\r\nKeep-Alive: timeout=30, max=300" else "close"
        val hdrBytes = buildString(192 + extraHeaders.length) {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append(extraHeaders)
            append("Connection: ").append(connHdr).append("\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)

        if (body.isEmpty() || code == 204 || code == 304) {
            out.write(hdrBytes)
        } else if (hdrBytes.size + body.size <= 64 * 1024) {
            val combined = ByteArray(hdrBytes.size + body.size)
            System.arraycopy(hdrBytes, 0, combined, 0, hdrBytes.size)
            System.arraycopy(body, 0, combined, hdrBytes.size, body.size)
            out.write(combined)
        } else {
            out.write(hdrBytes)
            out.write(body)
        }
        out.flush()
    }

    fun readAsciiLine(ins: InputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = ins.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (b != '\r'.code && sb.length < 8192) sb.append(b.toChar())
        }
    }

    fun readSmallBodyBytes(ins: InputStream, contentLen: Long, maxBytes: Int): ByteArray {
        val target = contentLen.coerceIn(0L, maxBytes.toLong()).toInt()
        val out = ByteArray(target)
        var off = 0
        while (off < target) {
            val n = ins.read(out, off, target - off)
            if (n <= 0) break
            off += n
        }
        val rem = contentLen - off
        if (rem > 0L) drainSmallBody(ins, rem)
        return if (off == target) out else out.copyOf(off)
    }

    fun readSmallBody(ins: InputStream, contentLen: Long, maxBytes: Int): String =
        String(readSmallBodyBytes(ins, contentLen, maxBytes), Charsets.UTF_8)

    fun drainSmallBody(ins: InputStream, bytes: Long) {
        var rem = bytes.coerceIn(0L, 1_048_576L)
        val scratch = ByteArray(4096)
        while (rem > 0L) {
            val n = ins.read(scratch, 0, minOf(scratch.size.toLong(), rem).toInt())
            if (n <= 0) break
            rem -= n
        }
    }

    fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0) pair.substring(eq + 1) else ""
            runCatching { map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8") }
        }
        return map
    }

    fun jsonEsc(s: String): String = buildString(s.length + 8) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }

    fun describeUserAgent(uaRaw: String?): String {
        val ua = uaRaw.orEmpty()
        val os = when {
            ua.contains("Windows", true) -> "Windows PC"
            ua.contains("Macintosh", true) || ua.contains("Mac OS X", true) -> "Mac"
            ua.contains("iPad", true) -> "iPad"
            ua.contains("iPhone", true) -> "iPhone"
            ua.contains("Android", true) -> "Android"
            ua.contains("Linux", true) -> "Linux PC"
            else -> "Browser"
        }
        val br = when {
            ua.contains("Edg/", true) -> "Edge"
            ua.contains("Chrome/", true) -> "Chrome"
            ua.contains("Firefox/", true) -> "Firefox"
            ua.contains("Safari/", true) -> "Safari"
            else -> ""
        }
        return if (br.isNotEmpty()) "$os · $br" else os
    }

    fun randomHex(bytes: Int): String {
        val raw = ByteArray(bytes)
        SecureRandom().nextBytes(raw)
        return raw.joinToString("") { "%02x".format(it) }
    }
}

