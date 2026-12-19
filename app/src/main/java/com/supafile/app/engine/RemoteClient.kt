package com.supafile.app.engine

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Zero-dependency WebDAV / WebDAVS (Nextcloud, ownCloud, Synology, QNAP) and
 * FTP / Explicit FTPS (routers, NAS, PCs) client with Keystore-encrypted credentials.
 */
object RemoteClient {

    private const val KEY_ALIAS = "supafile_remote_mounts_v1"
    private const val STORE_FILE = "remote_mounts.bin"
    private const val TIMEOUT_MS = 12_000

    enum class Protocol { WEBDAV, FTP }

    data class MountProfile(
        val id: String = UUID.randomUUID().toString(),
        val title: String,
        val protocol: Protocol,
        val host: String,
        val port: Int,
        val basePath: String,
        val username: String,
        val password: String,
        val secure: Boolean
    )

    data class RemoteEntry(
        val name: String,
        val remotePath: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long
    )

    // ------------------------------------------------- Encrypted Profile Store

    fun listProfiles(context: Context): List<MountProfile> = runCatching {
        val f = File(context.filesDir, STORE_FILE)
        if (!f.isFile || f.length() <= 16L) return emptyList()
        val raw = decryptBytes(f.readBytes()).toString(StandardCharsets.UTF_8)
        val arr = JSONArray(raw)
        val out = ArrayList<MountProfile>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                MountProfile(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    title = o.optString("title", "Server"),
                    protocol = runCatching { Protocol.valueOf(o.optString("protocol", "WEBDAV")) }
                        .getOrDefault(Protocol.WEBDAV),
                    host = o.optString("host"),
                    port = o.optInt("port", 443),
                    basePath = o.optString("basePath", "/"),
                    username = o.optString("username"),
                    password = o.optString("password"),
                    secure = o.optBoolean("secure", true)
                )
            )
        }
        out
    }.getOrDefault(emptyList())

    fun saveProfile(context: Context, profile: MountProfile) {
        val current = listProfiles(context).toMutableList()
        val idx = current.indexOfFirst { it.id == profile.id }
        if (idx >= 0) current[idx] = profile else current.add(profile)
        persistProfiles(context, current)
    }

    fun deleteProfile(context: Context, id: String) {
        val updated = listProfiles(context).filterNot { it.id == id }
        persistProfiles(context, updated)
    }

    private fun persistProfiles(context: Context, list: List<MountProfile>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("title", p.title)
                    put("protocol", p.protocol.name)
                    put("host", p.host)
                    put("port", p.port)
                    put("basePath", p.basePath)
                    put("username", p.username)
                    put("password", p.password)
                    put("secure", p.secure)
                }
            )
        }
        val enc = encryptBytes(arr.toString().toByteArray(StandardCharsets.UTF_8))
        File(context.filesDir, STORE_FILE).writeBytes(enc)
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encryptBytes(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        return ByteArray(1 + iv.size + body.size).also { out ->
            out[0] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(body, 0, out, 1 + iv.size, body.size)
        }
    }

    private fun decryptBytes(blob: ByteArray): ByteArray {
        val ivLen = blob[0].toInt() and 0xFF
        val iv = blob.copyOfRange(1, 1 + ivLen)
        val body = blob.copyOfRange(1 + ivLen, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(body)
    }

    // ------------------------------------------------- Unified Remote Operations

    @Throws(IOException::class)
    fun listDirectory(profile: MountProfile, remotePath: String): List<RemoteEntry> =
        when (profile.protocol) {
            Protocol.WEBDAV -> webdavList(profile, remotePath)
            Protocol.FTP -> ftpList(profile, remotePath)
        }

    @Throws(IOException::class)
    fun downloadToFile(
        profile: MountProfile,
        remotePath: String,
        dest: File,
        onProgress: ((Long) -> Unit)? = null
    ) {
        when (profile.protocol) {
            Protocol.WEBDAV -> webdavDownload(profile, remotePath, dest, onProgress)
            Protocol.FTP -> ftpDownload(profile, remotePath, dest, onProgress)
        }
    }

    @Throws(IOException::class)
    fun uploadFile(
        profile: MountProfile,
        localFile: File,
        remoteDir: String,
        onProgress: ((Long) -> Unit)? = null
    ) {
        val targetPath = joinRemotePath(remoteDir, localFile.name)
        when (profile.protocol) {
            Protocol.WEBDAV -> webdavUpload(profile, localFile, targetPath, onProgress)
            Protocol.FTP -> ftpUpload(profile, localFile, targetPath, onProgress)
        }
    }

    @Throws(IOException::class)
    fun createFolder(profile: MountProfile, remoteDir: String, folderName: String) {
        val targetPath = joinRemotePath(remoteDir, folderName)
        when (profile.protocol) {
            Protocol.WEBDAV -> webdavMkcol(profile, targetPath)
            Protocol.FTP -> ftpMkdir(profile, targetPath)
        }
    }

    @Throws(IOException::class)
    fun deleteRemote(profile: MountProfile, entry: RemoteEntry) {
        when (profile.protocol) {
            Protocol.WEBDAV -> webdavDelete(profile, entry.remotePath, entry.isDirectory)
            Protocol.FTP -> ftpDelete(profile, entry.remotePath, entry.isDirectory)
        }
    }

    fun normalizeRemotePath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        return "/" + trimmed.trim('/').replace(Regex("/+"), "/")
    }

    fun joinRemotePath(dir: String, child: String): String {
        val base = normalizeRemotePath(dir)
        val cleanChild = child.trim('/')
        return if (base == "/") "/$cleanChild" else "$base/$cleanChild"
    }

    // ------------------------------------------------- WebDAV Implementation

    private fun buildWebdavUrl(profile: MountProfile, remotePath: String, trailingSlash: Boolean): URL {
        val rawHost = profile.host.trim()
        val fullBase = if (rawHost.startsWith("http://", true) || rawHost.startsWith("https://", true)) {
            URL(rawHost)
        } else {
            val scheme = if (profile.secure) "https" else "http"
            val defaultPort = if (profile.secure) 443 else 80
            val portPart = if (profile.port <= 0 || profile.port == defaultPort) "" else ":${profile.port}"
            URL("$scheme://$rawHost$portPart${normalizeRemotePath(profile.basePath)}")
        }
        val baseUrlPath = fullBase.path.trimEnd('/')
        val relSegments = normalizeRemotePath(remotePath)
            .trim('/')
            .split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val combinedPath = buildString {
            append(baseUrlPath)
            if (relSegments.isNotEmpty()) {
                append('/').append(relSegments)
            } else if (isEmpty()) {
                append('/')
            }
            if (trailingSlash && !endsWith('/')) append('/')
        }
        return URL(fullBase.protocol, fullBase.host, fullBase.port, combinedPath)
    }

    private fun openWebdavConn(
        profile: MountProfile,
        url: URL,
        method: String
    ): HttpURLConnection {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS * 2
            instanceFollowRedirects = true
            useCaches = false
        }
        try {
            conn.requestMethod = method
        } catch (_: Throwable) {
            // HttpURLConnection restricts non-standard verbs on some OEM JVMs unless reflected
            val field = HttpURLConnection::class.java.getDeclaredField("method")
            field.isAccessible = true
            field.set(conn, method)
        }
        if (profile.username.isNotEmpty() || profile.password.isNotEmpty()) {
            val token = Base64.encodeToString(
                "${profile.username}:${profile.password}".toByteArray(StandardCharsets.UTF_8),
                Base64.NO_WRAP
            )
            conn.setRequestProperty("Authorization", "Basic $token")
        }
        return conn
    }

    private fun webdavList(profile: MountProfile, remotePath: String): List<RemoteEntry> {
        val reqUrl = buildWebdavUrl(profile, remotePath, trailingSlash = true)
        val conn = openWebdavConn(profile, reqUrl, "PROPFIND")
        conn.setRequestProperty("Depth", "1")
        conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8")
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:allprop/></d:propfind>"""
            .toByteArray(StandardCharsets.UTF_8)
        conn.doOutput = true
        conn.outputStream.use { it.write(body) }

        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw IOException("WebDAV HTTP $code")
        }

        val reqPathDecoded = percentDecodePath(reqUrl.path).trimEnd('/')
        val entries = ArrayList<RemoteEntry>()

        conn.inputStream.use { ins ->
            val xpp = Xml.newPullParser()
            xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            xpp.setInput(ins, "UTF-8")

            var inResponse = false
            var inResourceType = false
            var href = ""
            var displayName = ""
            var isCollection = false
            var contentLen = 0L
            var lastMod = 0L
            var currentTag = ""

            var ev = xpp.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> {
                        val tag = xpp.name.substringAfter(':').lowercase(Locale.ROOT)
                        currentTag = tag
                        when (tag) {
                            "response" -> {
                                inResponse = true
                                href = ""
                                displayName = ""
                                isCollection = false
                                contentLen = 0L
                                lastMod = 0L
                            }
                            "resourcetype" -> if (inResponse) inResourceType = true
                            "collection" -> if (inResourceType) isCollection = true
                        }
                    }
                    XmlPullParser.TEXT -> if (inResponse) {
                        val txt = xpp.text?.trim().orEmpty()
                        if (txt.isNotEmpty()) {
                            when (currentTag) {
                                "href" -> if (href.isEmpty()) href = txt
                                "displayname" -> if (displayName.isEmpty()) displayName = txt
                                "getcontentlength" -> contentLen = txt.toLongOrNull() ?: contentLen
                                "getlastmodified" -> lastMod = parseHttpDate(txt)
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = xpp.name.substringAfter(':').lowercase(Locale.ROOT)
                        if (tag == "resourcetype") inResourceType = false
                        if (tag == "response" && inResponse) {
                            inResponse = false
                            val hrefPath = resolveWebdavHrefPath(reqUrl, href) ?: href
                            val decodedHref = percentDecodePath(hrefPath).trimEnd('/')
                            if (decodedHref.isNotEmpty() && !decodedHref.equals(reqPathDecoded, ignoreCase = false)) {
                                // Resolve downloads from the href segment; displayName is only a label.
                                val hrefLeaf = decodedHref.substringAfterLast('/')
                                val displayLeaf = displayName.ifEmpty { hrefLeaf }
                                if (hrefLeaf.isNotEmpty() && displayLeaf.isNotEmpty()) {
                                    entries.add(
                                        RemoteEntry(
                                            name = displayLeaf,
                                            remotePath = joinRemotePath(remotePath, hrefLeaf),
                                            isDirectory = isCollection,
                                            size = if (isCollection) 0L else contentLen,
                                            lastModified = lastMod
                                        )
                                    )
                                }
                            }
                        }
                        currentTag = ""
                    }
                }
                ev = xpp.next()
            }
        }
        conn.disconnect()
        return entries.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    private fun webdavDownload(
        profile: MountProfile,
        remotePath: String,
        dest: File,
        onProgress: ((Long) -> Unit)?
    ) {
        val url = buildWebdavUrl(profile, remotePath, trailingSlash = false)
        val conn = openWebdavConn(profile, url, "GET")
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw IOException("WebDAV download HTTP $code")
        }
        dest.parentFile?.mkdirs()
        BufferedInputStream(conn.inputStream, 64 * 1024).use { ins ->
            BufferedOutputStream(FileOutputStream(dest), 64 * 1024).use { out ->
                val buf = ByteArray(64 * 1024)
                var copied = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    copied += n
                    onProgress?.invoke(copied)
                }
            }
        }
        conn.disconnect()
    }

    private fun webdavUpload(
        profile: MountProfile,
        localFile: File,
        remotePath: String,
        onProgress: ((Long) -> Unit)?
    ) {
        val url = buildWebdavUrl(profile, remotePath, trailingSlash = false)
        val conn = openWebdavConn(profile, url, "PUT")
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(localFile.length())
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        // A concurrent upload must not replace an existing WebDAV resource.
        conn.setRequestProperty("If-None-Match", "*")
        BufferedInputStream(FileInputStream(localFile), 64 * 1024).use { ins ->
            BufferedOutputStream(conn.outputStream, 64 * 1024).use { out ->
                val buf = ByteArray(64 * 1024)
                var sent = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    sent += n
                    onProgress?.invoke(sent)
                }
            }
        }
        val code = conn.responseCode
        conn.disconnect()
        if (code !in 200..299) throw IOException("WebDAV upload HTTP $code")
    }

    private fun webdavMkcol(profile: MountProfile, remotePath: String) {
        val url = buildWebdavUrl(profile, remotePath, trailingSlash = true)
        val conn = openWebdavConn(profile, url, "MKCOL")
        val code = conn.responseCode
        conn.disconnect()
        if (code !in 200..299) {
            val kind = when (code) {
                401 -> "ERR_AUTH"
                403 -> "ERR_PERMISSION"
                405, 409, 423 -> "ERR_EXISTS"
                else -> "ERR_IO"
            }
            throw IOException("$kind: MKCOL HTTP $code")
        }
    }

    private fun webdavDelete(profile: MountProfile, remotePath: String, isDir: Boolean) {
        val url = buildWebdavUrl(profile, remotePath, trailingSlash = isDir)
        val conn = openWebdavConn(profile, url, "DELETE")
        val code = conn.responseCode
        conn.disconnect()
        if (code !in 200..299 && code != 404) throw IOException("WebDAV DELETE HTTP $code")
    }

    private fun parseHttpDate(raw: String): Long = runCatching {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(raw)?.time ?: 0L
    }.getOrDefault(0L)

    /**
     * Resolves a PROPFIND `<href>` (absolute URL, absolute path, or path relative to
     * the request URL) to its raw path. Returns `null` when the value cannot be parsed.
     */
    internal fun resolveWebdavHrefPath(baseUrl: URL, href: String): String? {
        val trimmed = href.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { URL(baseUrl, trimmed).path }.getOrNull()
    }

    /**
     * Percent-decodes a URL path without treating `+` as a space (unlike
     * `URLDecoder`, which is for `application/x-www-form-urlencoded` bodies).
     * Malformed escapes are left untouched.
     */
    internal fun percentDecodePath(raw: String): String {
        if (raw.indexOf('%') < 0) return raw
        val bytes = raw.toByteArray(Charsets.UTF_8)
        val out = ByteArray(bytes.size)
        var n = 0
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            if (b == '%'.code && i + 2 < bytes.size) {
                val hi = hexDigit(bytes[i + 1].toInt() and 0xFF)
                val lo = hexDigit(bytes[i + 2].toInt() and 0xFF)
                if (hi >= 0 && lo >= 0) {
                    out[n++] = ((hi shl 4) or lo).toByte()
                    i += 3
                    continue
                }
            }
            out[n++] = bytes[i]
            i++
        }
        return String(out, 0, n, Charsets.UTF_8)
    }

    private fun hexDigit(c: Int): Int = when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }

    // ------------------------------------------------- FTP / FTPS Implementation

    private class FtpSession(val profile: MountProfile) : AutoCloseable {
        private var socket: Socket
        private var reader: BufferedReader
        private var writer: BufferedWriter

        init {
            val port = if (profile.port > 0) profile.port else 21
            val rawSock = Socket()
            rawSock.connect(InetSocketAddress(profile.host.trim(), port), TIMEOUT_MS)
            rawSock.soTimeout = TIMEOUT_MS * 2
            socket = rawSock
            reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))

            expect2xx(readReply())
            if (profile.secure) {
                val authReply = sendCmd("AUTH TLS")
                if (authReply.first !in 200..299) {
                    throw IOException("FTPS AUTH TLS rejected: ${authReply.second}")
                }
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = sslFactory.createSocket(socket, profile.host.trim(), port, true) as SSLSocket
                ssl.startHandshake()
                socket = ssl
                reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
                sendCmd("PBSZ 0")
                sendCmd("PROT P")
            }
            val user = profile.username.ifEmpty { "anonymous" }
            val uReply = sendCmd("USER $user")
            if (uReply.first == 331) {
                val pReply = sendCmd("PASS ${profile.password}")
                if (pReply.first !in 200..299) throw IOException("FTP login failed: ${pReply.second}")
            } else if (uReply.first !in 200..299) {
                throw IOException("FTP USER rejected: ${uReply.second}")
            }
            sendCmd("OPTS UTF8 ON")
            sendCmd("TYPE I")
        }

        fun sendCmd(cmd: String): Pair<Int, String> {
            writer.write("$cmd\r\n")
            writer.flush()
            return readReply()
        }

        fun readReply(): Pair<Int, String> {
            val first = reader.readLine() ?: throw IOException("FTP connection closed")
            if (first.length < 3) return 500 to first
            val code = first.substring(0, 3).toIntOrNull() ?: 500
            if (first.length > 3 && first[3] == '-') {
                val sb = StringBuilder(first)
                val endPrefix = "$code "
                while (true) {
                    val line = reader.readLine() ?: break
                    sb.append('\n').append(line)
                    if (line.startsWith(endPrefix)) break
                }
                return code to sb.toString()
            }
            return code to first
        }

        fun expect2xx(reply: Pair<Int, String>) {
            if (reply.first !in 200..299) throw IOException("FTP ${reply.second}")
        }

        fun openPassiveDataSocket(): Socket {
            val epsv = sendCmd("EPSV")
            var dataHost = profile.host.trim()
            var dataPort = -1
            if (epsv.first == 229) {
                val m = Regex("\\(\\|\\|\\|(\\d+)\\|\\)").find(epsv.second)
                if (m != null) dataPort = m.groupValues[1].toIntOrNull() ?: -1
            }
            if (dataPort <= 0) {
                val pasv = sendCmd("PASV")
                if (pasv.first != 227) throw IOException("FTP PASV failed: ${pasv.second}")
                val nums = Regex("(\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)").find(pasv.second)
                    ?: throw IOException("Invalid PASV reply")
                val g = nums.groupValues
                val candHost = "${g[1]}.${g[2]}.${g[3]}.${g[4]}"
                if (candHost != "0.0.0.0" && !candHost.startsWith("127.")) {
                    dataHost = candHost
                }
                dataPort = (g[5].toInt() shl 8) + g[6].toInt()
            }
            val ds = Socket()
            ds.connect(InetSocketAddress(dataHost, dataPort), TIMEOUT_MS)
            ds.soTimeout = TIMEOUT_MS * 2
            if (profile.secure && socket is SSLSocket) {
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val sslData = sslFactory.createSocket(ds, dataHost, dataPort, true) as SSLSocket
                sslData.useClientMode = true
                sslData.startHandshake()
                return sslData
            }
            return ds
        }

        fun fullFtpPath(remotePath: String): String {
            val base = normalizeRemotePath(profile.basePath)
            val rel = normalizeRemotePath(remotePath)
            return if (base == "/") rel else if (rel == "/") base else "$base$rel"
        }

        override fun close() {
            runCatching { sendCmd("QUIT") }
            runCatching { socket.close() }
        }
    }

    private fun ftpList(profile: MountProfile, remotePath: String): List<RemoteEntry> {
        FtpSession(profile).use { ftp ->
            val target = ftp.fullFtpPath(remotePath)
            val cwd = ftp.sendCmd("CWD $target")
            if (cwd.first !in 200..299) throw IOException("Cannot open $target")

            val lines = ArrayList<String>()
            var usedMlsd = false
            runCatching {
                val ds = ftp.openPassiveDataSocket()
                val r = ftp.sendCmd("MLSD")
                if (r.first in 100..199 || r.first in 200..299) {
                    usedMlsd = true
                    ds.getInputStream().bufferedReader(StandardCharsets.UTF_8).useLines { seq ->
                        seq.forEach { lines.add(it) }
                    }
                    ds.close()
                    if (r.first in 100..199) ftp.readReply()
                } else {
                    ds.close()
                }
            }

            if (!usedMlsd) {
                val ds = ftp.openPassiveDataSocket()
                val r = ftp.sendCmd("LIST -a")
                if (r.first !in 100..299) {
                    ds.close()
                    throw IOException("FTP LIST failed: ${r.second}")
                }
                ds.getInputStream().bufferedReader(StandardCharsets.UTF_8).useLines { seq ->
                    seq.forEach { lines.add(it) }
                }
                ds.close()
                if (r.first in 100..199) ftp.readReply()
            }

            val out = ArrayList<RemoteEntry>()
            for (line in lines) {
                val parsed = if (usedMlsd) parseMlsdLine(line, remotePath) else parseListLine(line, remotePath)
                if (parsed != null && parsed.name != "." && parsed.name != "..") {
                    out.add(parsed)
                }
            }
            return out.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }

    private fun parseMlsdLine(line: String, parentPath: String): RemoteEntry? {
        val spaceIdx = line.indexOf(' ')
        if (spaceIdx <= 0) return null
        val facts = line.substring(0, spaceIdx)
        val name = line.substring(spaceIdx + 1).trim()
        if (name.isEmpty()) return null
        var isDir = false
        var size = 0L
        for (fact in facts.split(';')) {
            val eq = fact.indexOf('=')
            if (eq <= 0) continue
            val k = fact.substring(0, eq).lowercase(Locale.ROOT)
            val v = fact.substring(eq + 1)
            when (k) {
                "type" -> {
                    val vl = v.lowercase(Locale.ROOT)
                    if (vl == "cdir" || vl == "pdir") return null
                    isDir = vl == "dir"
                }
                "size", "sizd" -> size = v.toLongOrNull() ?: size
            }
        }
        return RemoteEntry(name, joinRemotePath(parentPath, name), isDir, size, 0L)
    }

    private fun parseListLine(line: String, parentPath: String): RemoteEntry? {
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("total ")) return null
        // Unix style: drwxr-xr-x 2 user group 4096 Jan 01 12:00 filename
        val parts = t.split(Regex("\\s+"), limit = 9)
        if (parts.size >= 9 && (parts[0].startsWith('d') || parts[0].startsWith('-') || parts[0].startsWith('l'))) {
            val isDir = parts[0].startsWith('d')
            val size = parts[4].toLongOrNull() ?: 0L
            val rawName = parts[8].substringBefore(" -> ").trim()
            if (rawName.isEmpty()) return null
            return RemoteEntry(rawName, joinRemotePath(parentPath, rawName), isDir, if (isDir) 0L else size, 0L)
        }
        // Windows/DOS FTP style: 01-10-26 02:15PM <DIR> FolderName
        val dos = t.split(Regex("\\s+"), limit = 4)
        if (dos.size == 4) {
            val isDir = dos[2].equals("<DIR>", ignoreCase = true)
            val size = if (isDir) 0L else (dos[2].toLongOrNull() ?: 0L)
            val name = dos[3].trim()
            return RemoteEntry(name, joinRemotePath(parentPath, name), isDir, size, 0L)
        }
        return null
    }

    private fun ftpDownload(
        profile: MountProfile,
        remotePath: String,
        dest: File,
        onProgress: ((Long) -> Unit)?
    ) {
        FtpSession(profile).use { ftp ->
            val target = ftp.fullFtpPath(remotePath)
            val ds = ftp.openPassiveDataSocket()
            val r = ftp.sendCmd("RETR $target")
            if (r.first !in 100..299) {
                ds.close()
                throw IOException("FTP RETR failed: ${r.second}")
            }
            dest.parentFile?.mkdirs()
            BufferedInputStream(ds.getInputStream(), 64 * 1024).use { ins ->
                BufferedOutputStream(FileOutputStream(dest), 64 * 1024).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        copied += n
                        onProgress?.invoke(copied)
                    }
                }
            }
            ds.close()
            if (r.first in 100..199) ftp.readReply()
        }
    }

    private fun ftpUpload(
        profile: MountProfile,
        localFile: File,
        remotePath: String,
        onProgress: ((Long) -> Unit)?
    ) {
        FtpSession(profile).use { ftp ->
            val target = ftp.fullFtpPath(remotePath)
            val ds = ftp.openPassiveDataSocket()
            val r = ftp.sendCmd("STOR $target")
            if (r.first !in 100..299) {
                ds.close()
                throw IOException("FTP STOR failed: ${r.second}")
            }
            BufferedInputStream(FileInputStream(localFile), 64 * 1024).use { ins ->
                BufferedOutputStream(ds.getOutputStream(), 64 * 1024).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        sent += n
                        onProgress?.invoke(sent)
                    }
                }
            }
            ds.close()
            if (r.first in 100..199) ftp.expect2xx(ftp.readReply())
        }
    }

    private fun ftpMkdir(profile: MountProfile, remotePath: String) {
        FtpSession(profile).use { ftp ->
            val reply = ftp.sendCmd("MKD ${ftp.fullFtpPath(remotePath)}")
            if (reply.first !in 200..299) {
                val kind = when (reply.first) {
                    530 -> "ERR_AUTH"
                    550 -> "ERR_EXISTS"
                    else -> "ERR_IO"
                }
                throw IOException("$kind: ${reply.second}")
            }
        }
    }

    private fun ftpDelete(profile: MountProfile, remotePath: String, isDir: Boolean) {
        FtpSession(profile).use { ftp ->
            val cmd = if (isDir) "RMD" else "DELE"
            ftp.expect2xx(ftp.sendCmd("$cmd ${ftp.fullFtpPath(remotePath)}"))
        }
    }
}

