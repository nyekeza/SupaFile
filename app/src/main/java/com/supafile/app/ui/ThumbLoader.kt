package com.supafile.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque

/**
 * LIFO-prioritized image, video, and document thumbnail loader with RAM `LruCache`
 * and bounded disk cache, decoding full EXIF-oriented frames via `ImageDecoder`.
 */
object ThumbLoader {

    private val maxCacheKb: Int = run {
        val heapKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        (heapKb / 8).coerceIn(8 * 1024, 64 * 1024)
    }

    /** Tracks the latest cache key stored per file path for 0 ms ImageViewer placeholders. */
    private val latestKeyByPath = ConcurrentHashMap<String, String>(512)

    private val cache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)

        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            if (newValue == null) {
                val path = key.substringBeforeLast('|', "")
                if (path.isNotEmpty()) latestKeyByPath.remove(path, key)
            }
        }
    }

    /** Release optional thumbnails when Android reports memory pressure. */
    fun trimMemory() {
        cache.evictAll()
        latestKeyByPath.clear()
        misses.clear()
    }

    private const val DISK_DIR_NAME = "thumbs"
    private const val MAX_DISK_BYTES = 36L * 1024L * 1024L

    /** Returns any already-decoded RAM thumbnail for [path] in O(1) time without I/O. */
    fun peekAny(path: String): Bitmap? {
        val k = latestKeyByPath[path] ?: return null
        return cache.get(k)?.takeIf { !it.isRecycled }
    }

    /** Carries already-decoded RAM thumbnails across file or folder renames with zero re-decode. */
    fun relocatePaths(renames: List<Pair<String, String>>) {
        if (renames.isEmpty()) return
        val snap = cache.snapshot()
        if (snap.isEmpty()) return
        for ((key, bmp) in snap) {
            if (bmp == null || bmp.isRecycled) continue
            val pipe = key.lastIndexOf('|')
            if (pipe <= 0) continue
            val oldPath = key.substring(0, pipe)
            val suffix = key.substring(pipe)
            val newPath = com.supafile.app.model.FileUtils.relocatePath(oldPath, renames)
            if (newPath != oldPath) {
                val newKey = newPath + suffix
                cache.put(newKey, bmp)
                latestKeyByPath.remove(oldPath)
                latestKeyByPath[newPath] = newKey
                misses.remove(newPath)
            }
        }
    }

    private fun diskThumbFile(cacheRoot: File, kind: String, path: String, targetPx: Int): File? {
        val f = File(path)
        val len = f.length()
        val mtime = f.lastModified()
        if (len <= 0L && mtime <= 0L) return null
        val dir = File(cacheRoot, DISK_DIR_NAME)
        val raw = "$kind|$path|$len|$mtime|$targetPx"
        var h = -3750763034362895579L // 64-bit FNV-1a offset basis
        for (i in raw.indices) {
            h = (h xor raw[i].code.toLong()) * 1099511628211L
        }
        return File(dir, "${java.lang.Long.toUnsignedString(h, 16)}.webp")
    }

    private fun readDiskThumb(diskFile: File?): Bitmap? {
        if (diskFile == null || !diskFile.isFile || diskFile.length() <= 0L) return null
        return runCatching { BitmapFactory.decodeFile(diskFile.absolutePath) }.getOrNull()
    }

    private fun writeDiskThumb(diskFile: File?, bitmap: Bitmap) {
        if (diskFile == null || bitmap.isRecycled) return
        runCatching {
            val parent = diskFile.parentFile ?: return
            if (!parent.exists()) parent.mkdirs()
            val tmp = File(parent, "${diskFile.name}.tmp")
            FileOutputStream(tmp).use { out ->
                val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                bitmap.compress(fmt, 82, out)
            }
            if (!tmp.renameTo(diskFile)) {
                tmp.delete()
            }
        }
    }

    /** Caps persistent `cacheDir/thumbs` to [MAX_DISK_BYTES], evicting oldest thumbnails first. */
    fun pruneDiskCache(cacheRoot: File) {
        val dir = File(cacheRoot, DISK_DIR_NAME)
        if (!dir.isDirectory) return
        val files = dir.listFiles() ?: return
        var total = 0L
        for (f in files) {
            if (f.name.endsWith(".tmp")) {
                runCatching { f.delete() }
            } else {
                total += f.length()
            }
        }
        if (total <= MAX_DISK_BYTES) return
        val sorted = files.filter { it.isFile }.sortedBy { it.lastModified() }
        val target = (MAX_DISK_BYTES * 8L) / 10L
        for (f in sorted) {
            if (total <= target) break
            val sz = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= sz
            }
        }
    }

    private val misses = java.util.Collections.synchronizedSet(HashSet<String>())
    private val main = Handler(Looper.getMainLooper())

    private val workDeque = LinkedBlockingDeque<Runnable>()
    /** Caps concurrent hardware video codec sessions so MediaCodec instances never starve. */
    private val videoCodecGate = java.util.concurrent.Semaphore(2)

    init {
        com.supafile.app.SupaFileApp.thumbLoaderInitialized = true
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        for (i in 0 until workers) {
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                while (true) {
                    try {
                        workDeque.takeFirst().run()
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: Throwable) {
                    }
                }
            }, "SupaThumb-$i").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun submitLifo(task: Runnable) {
        if (misses.size > 4096) misses.clear()
        if (workDeque.size > 256) {
            workDeque.pollLast()
        }
        workDeque.offerFirst(task)
    }

    fun load(
        view: ImageView,
        path: String,
        targetPx: Int,
        fallbackIcon: android.view.View? = null
    ) {
        view.tag = path
        val key = "$path|$targetPx"
        val cached = cache.get(key)
        if (cached != null) {
            latestKeyByPath[path] = key
            view.setImageBitmap(cached)
            view.visibility = android.view.View.VISIBLE
            fallbackIcon?.visibility = android.view.View.GONE
            return
        }
        view.setImageDrawable(null)
        if (fallbackIcon != null) {
            view.visibility = android.view.View.GONE
            fallbackIcon.visibility = android.view.View.VISIBLE
        }
        if (misses.contains(key)) return
        val cacheRoot = view.context.applicationContext.cacheDir
        submitLifo(Runnable {
            if (view.tag != path) return@Runnable
            val diskFile = diskThumbFile(cacheRoot, "img", path, targetPx)
            var fromDisk = true
            val bitmap = readDiskThumb(diskFile) ?: run {
                fromDisk = false
                decode(path, targetPx)
            }
            if (bitmap == null) {
                misses.add(key)
                return@Runnable
            }
            cache.put(key, bitmap)
            if (cache.get(key) === bitmap) latestKeyByPath[path] = key
            if (!fromDisk) writeDiskThumb(diskFile, bitmap)
            main.post {
                if (view.tag == path) {
                    view.setImageBitmap(bitmap)
                    view.visibility = android.view.View.VISIBLE
                    fallbackIcon?.visibility = android.view.View.GONE
                }
            }
        })
    }

    /**
     * Streams and decodes an image inside a random-access ZIP/CBZ archive (`archive://...`).
     * Keeps [fallbackIcon] visible until the decoded bitmap arrives.
     */
    fun loadArchiveImage(view: ImageView, fallbackIcon: android.view.View?, virtualPath: String, targetPx: Int) {
        view.tag = virtualPath
        val key = "archimg|$virtualPath|$targetPx"
        val cached = cache.get(key)
        if (cached != null) {
            view.setImageBitmap(cached)
            view.visibility = android.view.View.VISIBLE
            fallbackIcon?.visibility = android.view.View.GONE
            return
        }
        view.setImageDrawable(null)
        view.visibility = android.view.View.GONE
        fallbackIcon?.visibility = android.view.View.VISIBLE
        if (misses.contains(key)) return
        submitLifo(Runnable {
            if (view.tag != virtualPath) return@Runnable
            val raw = com.supafile.app.engine.Archives.readEntryBytesForThumb(virtualPath)
            val bitmap = if (raw != null) decodeBytes(raw, targetPx) else null
            if (bitmap == null) {
                val parsed = com.supafile.app.engine.Archives.parseVirtualUri(virtualPath)
                if (parsed == null || !com.supafile.app.engine.Archives.hasZipEncryptionFlag(parsed.first)) {
                    misses.add(key)
                }
                return@Runnable
            }
            cache.put(key, bitmap)
            main.post {
                if (view.tag == virtualPath) {
                    view.setImageBitmap(bitmap)
                    view.visibility = android.view.View.VISIBLE
                    fallbackIcon?.visibility = android.view.View.GONE
                }
            }
        })
    }

    /**
     * Aspect-accurate, software-backed video thumbnail extractor that skips solid-black
     * `0.0s` intro frames and avoids hardware codec exhaustion.
     */
    fun loadVideo(
        view: ImageView,
        path: String,
        targetPx: Int,
        fallbackIcon: android.view.View? = null
    ) {
        view.tag = path
        val key = "video|$path|$targetPx"
        val cached = cache.get(key)
        if (cached != null) {
            view.setImageBitmap(cached)
            view.visibility = android.view.View.VISIBLE
            fallbackIcon?.visibility = android.view.View.GONE
            return
        }
        view.setImageDrawable(null)
        if (fallbackIcon != null) {
            view.visibility = android.view.View.GONE
            fallbackIcon.visibility = android.view.View.VISIBLE
        }
        if (misses.contains(key)) return
        val cacheRoot = view.context.applicationContext.cacheDir
        submitLifo(Runnable {
            if (view.tag != path) return@Runnable
            val diskFile = diskThumbFile(cacheRoot, "vid", path, targetPx)
            var fromDisk = true
            val bitmap = readDiskThumb(diskFile) ?: run {
                fromDisk = false
                frame(path, targetPx)
            }
            if (bitmap == null) {
                misses.add(key)
                return@Runnable
            }
            cache.put(key, bitmap)
            if (cache.get(key) === bitmap) latestKeyByPath[path] = key
            if (!fromDisk) writeDiskThumb(diskFile, bitmap)
            main.post {
                if (view.tag == path) {
                    view.setImageBitmap(bitmap)
                    view.visibility = android.view.View.VISIBLE
                    fallbackIcon?.visibility = android.view.View.GONE
                }
            }
        })
    }

    /** What [loadOverlay] should extract. */
    enum class Kind { PDF, AUDIO_ART }

    /**
     * Preview that sits on top of the type icon and only appears once a bitmap exists.
     */
    fun loadOverlay(view: ImageView, path: String, targetPx: Int, kind: Kind) {
        view.tag = path
        val key = "${kind.name}|$path|$targetPx"
        val cached = cache.get(key)
        if (cached != null) {
            view.setImageBitmap(cached)
            view.visibility = android.view.View.VISIBLE
            return
        }
        view.setImageDrawable(null)
        view.visibility = android.view.View.GONE
        if (misses.contains(key)) return
        submitLifo(Runnable {
            if (view.tag != path) return@Runnable
            val bitmap = when (kind) {
                Kind.PDF -> pdfPage(path, targetPx)
                Kind.AUDIO_ART -> audioArt(path, targetPx)
            }
            if (bitmap == null) {
                misses.add(key)
                return@Runnable
            }
            cache.put(key, bitmap)
            main.post {
                if (view.tag == path) {
                    view.setImageBitmap(bitmap)
                    view.visibility = android.view.View.VISIBLE
                }
            }
        })
    }

    private fun pdfPage(path: String, targetPx: Int): Bitmap? {
        return try {
            android.os.ParcelFileDescriptor.open(
                File(path), android.os.ParcelFileDescriptor.MODE_READ_ONLY
            ).use { fd ->
                android.graphics.pdf.PdfRenderer(fd).use { renderer ->
                    if (renderer.pageCount <= 0) return null
                    renderer.openPage(0).use { page ->
                        val pw = page.width
                        val ph = page.height
                        if (pw <= 0 || ph <= 0) return null
                        val scale = targetPx.toFloat() / minOf(pw, ph).toFloat()
                        val w = (pw * scale).toInt().coerceAtLeast(1)
                        val h = (ph * scale).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(android.graphics.Color.WHITE)
                        page.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun audioArt(path: String, targetPx: Int): Bitmap? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val bytes = retriever.embeddedPicture ?: return null
            decodeBytes(bytes, targetPx)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun release(view: ImageView) {
        view.tag = null
        view.setImageDrawable(null)
    }

    private fun ensureSoftwareBitmap(bmp: Bitmap?): Bitmap? {
        if (bmp == null) return null
        if (bmp.width <= 0 || bmp.height <= 0) return null
        if (bmp.config == Bitmap.Config.HARDWARE) {
            return try {
                val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
                bmp.recycle()
                copy
            } catch (_: OutOfMemoryError) {
                bmp.recycle()
                null
            } catch (_: Throwable) {
                bmp
            }
        }
        return bmp
    }

    private fun scaleVideoBitmap(src: Bitmap, minSideTarget: Int): Bitmap {
        val w = src.width
        val h = src.height
        val minSide = minOf(w, h)
        if (minSide <= minSideTarget || w <= 0 || h <= 0) return src
        var scale = minSideTarget.toFloat() / minSide.toFloat()
        val maxSide = maxOf(w, h)
        if (maxSide * scale > minSideTarget * 3f) {
            scale = (minSideTarget * 3f) / maxSide.toFloat()
        }
        val dstW = (w * scale).toInt().coerceAtLeast(1)
        val dstH = (h * scale).toInt().coerceAtLeast(1)
        return try {
            val scaled = Bitmap.createScaledBitmap(src, dstW, dstH, true)
            if (scaled !== src) src.recycle()
            scaled
        } catch (_: OutOfMemoryError) {
            src
        }
    }

    /**
     * Fast 5x5 interior pixel check (< 0.01 ms) to detect pure-black `0.0s` fade-in frames
     * or fully transparent/blank decoder outputs.
     */
    private fun isMostlyBlankOrBlack(bmp: Bitmap): Boolean {
        if (bmp.config == Bitmap.Config.HARDWARE) return false
        val w = bmp.width
        val h = bmp.height
        if (w < 4 || h < 4) return false
        var nonBlackSamples = 0
        for (gy in 1..5) {
            val y = ((h * gy) / 6).coerceIn(0, h - 1)
            for (gx in 1..5) {
                val x = ((w * gx) / 6).coerceIn(0, w - 1)
                val c = bmp.getPixel(x, y)
                val a = c ushr 24
                if (a < 16) continue
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r > 14 || g > 14 || b > 14) {
                    nonBlackSamples++
                    if (nonBlackSamples >= 2) return false
                }
            }
        }
        return true
    }

    private fun frame(path: String, targetPx: Int): Bitmap? {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return null
        val px = targetPx.coerceIn(96, 640)

        videoCodecGate.acquire()
        try {
            var fallbackDarkFrame: Bitmap? = null
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(path)
                val durationMs = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val rawW = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
                )?.toIntOrNull() ?: 0
                val rawH = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                )?.toIntOrNull() ?: 0
                val rot = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
                )?.toIntOrNull() ?: 0
                val swapped = rot == 90 || rot == 270
                val vw = if (swapped) rawH else rawW
                val vh = if (swapped) rawW else rawH
                val (dstW, dstH) = if (vw > 0 && vh > 0) {
                    val minSide = minOf(vw, vh)
                    if (minSide > px) {
                        val s = px.toFloat() / minSide.toFloat()
                        (vw * s).toInt().coerceAtLeast(1) to (vh * s).toInt().coerceAtLeast(1)
                    } else {
                        vw to vh
                    }
                } else {
                    val box = (px * 16 / 10).coerceAtMost(1024)
                    box to box
                }

                fun extractCandidate(timeUs: Long, option: Int): Bitmap? {
                    val scaled = try {
                        if (timeUs >= 0L) {
                            retriever.getScaledFrameAtTime(timeUs, option, dstW, dstH)
                        } else {
                            null
                        }
                    } catch (_: Throwable) {
                        null
                    }
                    val softScaled = ensureSoftwareBitmap(scaled)
                    if (softScaled != null) return softScaled

                    val full = try {
                        if (timeUs >= 0L) retriever.getFrameAtTime(timeUs, option)
                        else retriever.frameAtTime
                    } catch (_: Throwable) {
                        null
                    }
                    val softFull = ensureSoftwareBitmap(full) ?: return null
                    return scaleVideoBitmap(softFull, px)
                }

                // Probe past black 0.00s fade-in first, then midpoint, then representative / 0s frame
                val candidates = LinkedHashSet<Long>(4)
                when {
                    durationMs >= 2500L -> {
                        candidates.add(minOf(durationMs * 200L, 3_000_000L))
                        candidates.add(durationMs * 500L)
                    }
                    durationMs >= 400L -> {
                        candidates.add(durationMs * 350L)
                    }
                }
                candidates.add(-1L)
                candidates.add(0L)

                for (tUs in candidates) {
                    val bmp = extractCandidate(
                        tUs,
                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    ) ?: continue
                    if (!isMostlyBlankOrBlack(bmp)) {
                        fallbackDarkFrame?.recycle()
                        return bmp
                    }
                    if (fallbackDarkFrame == null) {
                        fallbackDarkFrame = bmp
                    } else {
                        bmp.recycle()
                    }
                }
            } catch (_: OutOfMemoryError) {
                fallbackDarkFrame?.recycle()
                return null
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }

            // Secondary OS extractor fallback
            val osBox = (px * 16 / 10).coerceAtMost(1024)
            val osThumb = try {
                ensureSoftwareBitmap(ThumbnailUtils.createVideoThumbnail(file, Size(osBox, osBox), null))
            } catch (_: Throwable) {
                null
            }
            if (osThumb != null) {
                val scaledOs = scaleVideoBitmap(osThumb, px)
                if (fallbackDarkFrame == null || !isMostlyBlankOrBlack(scaledOs)) {
                    fallbackDarkFrame?.recycle()
                    return scaledOs
                }
                scaledOs.recycle()
            }
            return fallbackDarkFrame
        } finally {
            videoCodecGate.release()
        }
    }

    private fun configureDecoder(decoder: ImageDecoder, info: ImageDecoder.ImageInfo, px: Int) {
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.isMutableRequired = false
        val srcW = info.size.width
        val srcH = info.size.height
        if (srcW > 0 && srcH > 0) {
            val minSide = minOf(srcW, srcH)
            if (minSide > px) {
                var scale = px.toFloat() / minSide.toFloat()
                val maxSide = maxOf(srcW, srcH)
                if (maxSide * scale > px * 3f) {
                    scale = (px * 3f) / maxSide.toFloat()
                }
                val dstW = (srcW * scale).toInt().coerceAtLeast(1)
                val dstH = (srcH * scale).toInt().coerceAtLeast(1)
                decoder.setTargetSize(dstW, dstH)
            }
        }
    }

    private fun decode(path: String, targetPx: Int): Bitmap? {
        val px = targetPx.coerceAtLeast(96)
        val file = File(path)
        if (!file.exists()) return null

        // Primary path: native ImageDecoder — decodes from the real image (never blurry 160x120
        // embedded EXIF thumbnails), applies EXIF orientation, and scales by minSide for crisp centerCrop.
        try {
            val src = ImageDecoder.createSource(file)
            return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                configureDecoder(decoder, info, px)
            }
        } catch (_: OutOfMemoryError) {
            return null
        } catch (_: Throwable) {
        }

        // Fallback for non-standard containers
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            var minSide = minOf(bounds.outWidth, bounds.outHeight)
            while (minSide / (sample * 2) >= px) {
                sample *= 2
                minSide /= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(path, opts)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeBytes(bytes: ByteArray, targetPx: Int): Bitmap? {
        val px = targetPx.coerceAtLeast(96)
        try {
            val src = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
            return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                configureDecoder(decoder, info, px)
            }
        } catch (_: OutOfMemoryError) {
            return null
        } catch (_: Throwable) {
        }

        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            var minSide = minOf(bounds.outWidth, bounds.outHeight)
            while (minSide / (sample * 2) >= px) {
                sample *= 2
                minSide /= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }
}

