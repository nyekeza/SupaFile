package com.supafile.app.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.supafile.app.util.AppExecutors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * On-device OCR helper for embedding invisible searchable PDF text layers (`3 Tr`) when saving
 * photos/scans to PDF and for searching legacy image-only PDFs inside `PdfActivity`.
 */
object PdfOcrEngine {

    /** Normalized `[0..1]` top-down text run on a page image. */
    data class PdfTextRun(
        val text: String,
        val normLeft: Float,
        val normTop: Float,
        val normRight: Float,
        val normBottom: Float
    )

    private val warmUpRequested = AtomicBoolean(false)
    private val moduleReady = AtomicBoolean(false)

    /** Requests Google Play Services to ensure the on-device OCR module is ready (including sideloaded APKs). */
    fun warmUp(context: Context) {
        if (!warmUpRequested.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        AppExecutors.io {
            val ready = runCatching {
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                try {
                    val req = ModuleInstallRequest.newBuilder().addApi(recognizer).build()
                    Tasks.await(ModuleInstall.getClient(appCtx).installModules(req), 6L, TimeUnit.SECONDS)
                    true
                } finally {
                    recognizer.close()
                }
            }.getOrDefault(false)
            if (ready) moduleReady.set(true) else warmUpRequested.set(false)
        }
    }

    /**
     * Recognizes positioned text runs on [bitmap] on a background thread.
     * Degrades cleanly to `emptyList()` if Play Services OCR is unavailable or [cancelled].
     */
    fun recognizeTextRuns(
        context: Context?,
        bitmap: Bitmap,
        cancelled: AtomicBoolean = AtomicBoolean(false)
    ): List<PdfTextRun> {
        if (cancelled.get() || bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) {
            return emptyList()
        }
        var scaled: Bitmap? = null
        return try {
            val longest = max(bitmap.width, bitmap.height)
            val target = if (longest > 2240) {
                val r = 2240f / longest.toFloat()
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * r).roundToInt().coerceAtLeast(8),
                    (bitmap.height * r).roundToInt().coerceAtLeast(8),
                    true
                ).also { if (it !== bitmap) scaled = it }
            } else {
                bitmap
            }

            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            try {
                if (context != null && !moduleReady.get()) {
                    runCatching {
                        val req = ModuleInstallRequest.newBuilder().addApi(recognizer).build()
                        Tasks.await(
                            ModuleInstall.getClient(context.applicationContext).installModules(req),
                            4L,
                            TimeUnit.SECONDS
                        )
                        moduleReady.set(true)
                    }
                }
                val input = InputImage.fromBitmap(target, 0)
                val visionText = try {
                    Tasks.await(recognizer.process(input), 8L, TimeUnit.SECONDS)
                } catch (firstErr: Throwable) {
                    if (cancelled.get()) return emptyList()
                    val msg = firstErr.message.orEmpty() + " " + (firstErr.cause?.message.orEmpty())
                    if (msg.contains("Waiting for the text optional module", ignoreCase = true) ||
                        msg.contains("module", ignoreCase = true)
                    ) {
                        Thread.sleep(900L)
                        Tasks.await(recognizer.process(input), 8L, TimeUnit.SECONDS)
                    } else {
                        throw firstErr
                    }
                }
                if (cancelled.get() || visionText == null) return emptyList()
                extractRunsFromVisionText(visionText, target.width, target.height)
            } finally {
                runCatching { recognizer.close() }
            }
        } catch (_: Throwable) {
            emptyList()
        } finally {
            scaled?.recycle()
        }
    }

    private fun extractRunsFromVisionText(
        visionText: Text,
        imgW: Int,
        imgH: Int
    ): List<PdfTextRun> {
        val w = imgW.coerceAtLeast(1).toFloat()
        val h = imgH.coerceAtLeast(1).toFloat()
        val out = ArrayList<PdfTextRun>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val elements = line.elements
                val lineBox = line.boundingBox
                if (elements.isEmpty()) {
                    val txt = line.text.trim()
                    if (txt.isNotEmpty() && lineBox != null) {
                        addNormalizedRun(out, txt, lineBox, w, h)
                    }
                    continue
                }
                // Group words on the same line, splitting only across wide table/column gaps.
                var segText = StringBuilder()
                var segRect: Rect? = null
                var prevRight = Int.MIN_VALUE
                for (el in elements) {
                    val word = el.text.trim()
                    val box = el.boundingBox
                    if (word.isEmpty() || box == null) continue
                    val lineH = (box.height()).coerceAtLeast(8)
                    if (segRect != null && prevRight != Int.MIN_VALUE && (box.left - prevRight) > lineH * 1.8f) {
                        addNormalizedRun(out, segText.toString(), segRect, w, h)
                        segText = StringBuilder()
                        segRect = null
                    }
                    if (segText.isNotEmpty()) segText.append(' ')
                    segText.append(word)
                    segRect = if (segRect == null) {
                        Rect(box)
                    } else {
                        Rect(
                            minOf(segRect.left, box.left),
                            minOf(segRect.top, box.top),
                            maxOf(segRect.right, box.right),
                            maxOf(segRect.bottom, box.bottom)
                        )
                    }
                    prevRight = box.right
                }
                if (segText.isNotEmpty() && segRect != null) {
                    addNormalizedRun(out, segText.toString(), segRect, w, h)
                }
            }
        }

        out.sortWith { a, b ->
            val rowTol = max(a.normBottom - a.normTop, b.normBottom - b.normTop) * 0.55f
            if (kotlin.math.abs(a.normTop - b.normTop) <= rowTol) {
                a.normLeft.compareTo(b.normLeft)
            } else {
                a.normTop.compareTo(b.normTop)
            }
        }
        return out
    }

    private fun addNormalizedRun(
        out: MutableList<PdfTextRun>,
        rawText: String,
        box: Rect,
        imgW: Float,
        imgH: Float
    ) {
        val clean = rawText.trim()
        if (clean.isEmpty()) return
        val nl = (box.left / imgW).coerceIn(0f, 0.995f)
        val nt = (box.top / imgH).coerceIn(0f, 0.995f)
        val nr = (box.right / imgW).coerceIn(nl + 0.004f, 1f)
        val nb = (box.bottom / imgH).coerceIn(nt + 0.004f, 1f)
        out.add(PdfTextRun(clean, nl, nt, nr, nb))
    }

    /**
     * Synthesizes top-to-bottom searchable [PdfTextRun]s from extracted plain-text lines when a
     * digital PDF page's text is already known without needing OCR.
     */
    fun synthesizeRunsFromPlainText(pageText: String): List<PdfTextRun> {
        val lines = pageText
            .split('\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()
        val count = lines.size
        val stepY = (0.86f / count.coerceAtLeast(1)).coerceIn(0.012f, 0.045f)
        val out = ArrayList<PdfTextRun>(count)
        for ((idx, line) in lines.withIndex()) {
            val top = (0.06f + idx * stepY).coerceAtMost(0.95f)
            val bottom = (top + stepY * 0.78f).coerceAtMost(0.985f)
            val right = (0.08f + (line.length * 0.011f).coerceIn(0.12f, 0.84f)).coerceAtMost(0.94f)
            out.add(PdfTextRun(line, 0.08f, top, right, bottom))
        }
        return out
    }

    /**
     * Pure-JVM helper returning `[left, top, right, bottom]` normalized `[0..1]` match boxes for
     * every case-insensitive occurrence of [needle] across [runs].
     */
    fun findRunMatchBoxes(runs: List<PdfTextRun>, needle: String): List<FloatArray> {
        val q = needle.trim()
        if (q.isEmpty() || runs.isEmpty()) return emptyList()
        val out = ArrayList<FloatArray>()
        for (run in runs) {
            val txt = run.text
            if (txt.isEmpty()) continue
            val totalLen = txt.length.coerceAtLeast(1).toFloat()
            val runW = (run.normRight - run.normLeft).coerceAtLeast(0.005f)
            var from = 0
            while (true) {
                val hit = txt.indexOf(q, from, ignoreCase = true)
                if (hit < 0) break
                val end = (hit + q.length).coerceAtMost(txt.length)
                val l = (run.normLeft + (hit / totalLen) * runW).coerceIn(0f, 1f)
                val r = (run.normLeft + (end / totalLen) * runW).coerceIn(l + 0.005f, 1f)
                out.add(floatArrayOf(l, run.normTop, r, run.normBottom))
                from = hit + q.length.coerceAtLeast(1)
            }
        }
        return out
    }

    /**
     * Finds all case-insensitive occurrences of [needle] across [runs] and computes proportional
     * sub-run highlight boxes in `[0..1]` page coordinates.
     */
    fun findRunMatches(runs: List<PdfTextRun>, needle: String): List<RectF> =
        findRunMatchBoxes(runs, needle).map { RectF(it[0], it[1], it[2], it[3]) }
}

