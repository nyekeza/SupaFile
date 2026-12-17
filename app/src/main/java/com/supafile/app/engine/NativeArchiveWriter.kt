package com.supafile.app.engine

import com.supafile.app.model.FileItem
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/** Streaming writer using the libarchive already bundled for archive browsing. */
internal object NativeArchiveWriter {
    fun write(
        items: List<FileItem>, output: File, format: ArchiveFormat,
        totalBytes: Long, cancelled: AtomicBoolean?, onProgress: ((Int) -> Unit)?
    ): Boolean {
        var handle = 0L
        var ok = false
        try {
            handle = Archive.writeNew()
            if (format == ArchiveFormat.SEVEN_Z) {
                Archive.writeSetFormat7zip(handle)
                Archive.writeSetFormatOption(handle, null,
                    "compression-level".toByteArray(StandardCharsets.UTF_8),
                    "9".toByteArray(StandardCharsets.UTF_8))
            } else {
                Archive.writeSetFormatGnutar(handle)
                when (format) {
                    ArchiveFormat.TAR_GZ -> {
                        Archive.writeAddFilterGzip(handle)
                        Archive.writeSetFilterOption(handle, null,
                            "compression-level".toByteArray(StandardCharsets.UTF_8),
                            "9".toByteArray(StandardCharsets.UTF_8))
                    }
                    ArchiveFormat.TAR -> Archive.writeAddFilterNone(handle)
                    else -> throw IOException("Unsupported archive format")
                }
            }
            Archive.writeOpenFileName(handle, output.absolutePath.toByteArray(StandardCharsets.UTF_8))
            var written = 0L
            var lastPct = -1
            val usedNames = HashSet<String>()
            val outputPath = output.canonicalPath
            val buffer = ByteArray(64 * 1024)

            fun add(file: File, relative: String) {
                if (cancelled?.get() == true) throw IOException("Cancelled")
                if (Files.isSymbolicLink(file.toPath())) throw IOException("Symbolic links are not supported: $file")
                if (!file.exists() || file.canonicalPath == outputPath) throw IOException("Invalid archive input: $file")
                val directory = file.isDirectory
                if (!directory && !file.isFile) throw IOException("Unsupported archive input: $file")
                val size = if (directory) 0L else file.length()
                val entry = ArchiveEntry.new1()
                try {
                    ArchiveEntry.setPathnameUtf8(entry, if (directory) "$relative/" else relative)
                    ArchiveEntry.setFiletype(entry, if (directory) ArchiveEntry.AE_IFDIR else ArchiveEntry.AE_IFREG)
                    ArchiveEntry.setPerm(entry, if (directory) 493 else 420)
                    ArchiveEntry.setMtime(entry, file.lastModified() / 1000L, 0L)
                    ArchiveEntry.setSize(entry, size)
                    Archive.writeHeader(handle, entry)
                    if (!directory) {
                        var copied = 0L
                        FileInputStream(file).use { input ->
                            while (copied < size) {
                                if (cancelled?.get() == true) throw IOException("Cancelled")
                                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), size - copied).toInt())
                                if (n <= 0) throw IOException("File changed while archiving: $file")
                                val chunk = ByteBuffer.wrap(buffer, 0, n)
                                while (chunk.hasRemaining()) {
                                    if (cancelled?.get() == true) throw IOException("Cancelled")
                                    val before = chunk.position()
                                    Archive.writeData(handle, chunk)
                                    if (chunk.position() <= before) throw IOException("Archive writer made no progress")
                                }
                                copied += n
                                written += n
                                val pct = ((written.toDouble() * 100.0) / totalBytes.coerceAtLeast(1)).toInt().coerceIn(0, 99)
                                if (pct != lastPct) { lastPct = pct; onProgress?.invoke(pct) }
                            }
                            if (input.read() != -1) throw IOException("File changed while archiving: $file")
                        }
                    }
                    Archive.writeFinishEntry(handle)
                } finally {
                    ArchiveEntry.free(entry)
                }
                if (directory) {
                    val children = file.listFiles() ?: throw IOException("Cannot read folder: $file")
                    for (child in children) add(child, "$relative/${child.name}")
                }
            }

            for (item in items) {
                val source = File(item.path)
                var name = source.name
                if (name.isEmpty() || name == "." || name == "..") throw IOException("Invalid source name")
                val original = name
                var number = 1
                while (!usedNames.add(name)) { name = "$original ($number)"; number++ }
                add(source, name)
            }
            if (cancelled?.get() == true) throw IOException("Cancelled")
            Archive.writeClose(handle)
            ok = true
            onProgress?.invoke(100)
        } catch (_: Throwable) {
            // The caller reports failure or cancellation; incomplete archives are removed.
        } finally {
            if (handle != 0L) runCatching { Archive.writeFree(handle) }
            if (!ok) runCatching { output.delete() }
        }
        return ok
    }
}
