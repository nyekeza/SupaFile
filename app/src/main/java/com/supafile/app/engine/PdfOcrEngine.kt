package com.supafile.app.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.supafile.app.util.AppExecutors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * On-device OCR helper for embedding invisible searchable PDF text layers (`3 Tr`) when saving
 * photos/scans to PDF and for searching legacy image-only PDFs inside `PdfActivity`.
 *
 * The bundled ML Kit model is linked into the APK, so recognition needs neither Google Play
 * Services nor a first-run model download and therefore works on Huawei, Fire OS and other
 * de-Googled devices.
 *
 * Callers that persist results (the document index) must distinguish "the engine could not run"
 * from "the page genuinely has no text", or a single transient failure would be cached as an
 * empty document forever. [recognize] returns that distinction explicitly.
 */
object PdfOcrEngine {

    private const val TAG = "PdfOcrEngine"

    /** Hard ceiling for a single page, so a wedged recognizer can never stall an index run. */
    private const val OCR_TIMEOUT_SECONDS = 20L

    /**
     * The bundled model loads its TFLite graph from `assets/` on first use. That one-off cost is
     * several seconds on a budget device, so the first success gets a longer budget than steady
     * state; otherwise the initial page of every session times out and is saved with no text.
     */
    private const val OCR_FIRST_RUN_TIMEOUT_SECONDS = 90L

    /** Normalized `[0..1]` top-down text run on a page image. */
    data class PdfTextRun(
        val text: String,
        val normLeft: Float,
        val normTop: Float,
        val normRight: Float,
        val normBottom: Float
    )

    /** Outcome of reading a page: either text runs, or a reason the engine produced nothing. */
    sealed interface OcrResult {
        /** The engine ran and read [runs] (possibly empty for a blank page). */
        data class Read(val runs: List<PdfTextRun>) : OcrResult

        /**
         * The engine never ran — cancelled, unusable bitmap, or an unexpected failure. Nothing may
         * be cached for this page, because a retry could still yield text.
         */
        data object Unavailable : OcrResult
    }

    private val warmUpRequested = AtomicBoolean(false)

    /**
     * One shared recognizer for the process.
     *
     * Creating and closing a client per page is what the Play Services version did, because the
     * module had to be provisioned first. With the bundled model each `getClient` allocates a new
     * TFLite pipeline that loads ~11 MB of models from `assets/`, so doing it per page made the
     * first page of every session tear the model down mid-inference. ML Kit clients are designed
     * to be reused, so this keeps one alive and serializes access to it.
     */
    private val recognizerLock = Any()
    private var sharedRecognizer: TextRecognizer? = null

    /** True once a recognition has completed, so later calls use the steady-state timeout. */
    private val modelLoaded = AtomicBoolean(false)

    private fun recognizer(): TextRecognizer =
        synchronized(recognizerLock) {
            sharedRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                .also { sharedRecognizer = it }
        }

    /**
     * Loads the bundled model before the first page needs it.
     *
     * This previously only constructed and closed a client, which validated nothing: the model is
     * loaded lazily on the first `process` call, so the cost landed inside the first page's OCR
     * timeout instead. Running a tiny recognition here moves that cost to an explicit warm-up.
     */
    fun warmUp(context: Context) {
        if (!warmUpRequested.compareAndSet(false, true)) return
        AppExecutors.io {
            runCatching {
                val probe = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                try {
                    probe.eraseColor(android.graphics.Color.WHITE)
                    // Hold the same lock recognition uses: the shared client must never be
                    // driven by two threads at once.
                    synchronized(recognizerLock) {
                        Tasks.await(
                            recognizer().process(InputImage.fromBitmap(probe, 0)),
                            OCR_FIRST_RUN_TIMEOUT_SECONDS,
                            TimeUnit.SECONDS
                        )
                    }
                    modelLoaded.set(true)
                } finally {
                    probe.recycle()
                }
            }.onFailure {
                Log.w(TAG, "OCR warm-up failed", it)
                warmUpRequested.set(false)
            }
        }
    }

    /**
     * Recognizes positioned text runs on [bitmap] on a background thread.
     *
     * Returns [OcrResult.Unavailable] when the engine could not run, so an empty list always means
     * "this page has no text" rather than "something went wrong". [recognizeTextRuns] is the
     * lenient wrapper for callers that only need the runs.
     */
    fun recognize(
        bitmap: Bitmap,
        cancelled: AtomicBoolean = AtomicBoolean(false)
    ): OcrResult {
        if (cancelled.get() || bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) {
            return OcrResult.Unavailable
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

            val timeout = if (modelLoaded.get()) {
                OCR_TIMEOUT_SECONDS
            } else {
                OCR_FIRST_RUN_TIMEOUT_SECONDS
            }
            val visionText = synchronized(recognizerLock) {
                runCatching {
                    Tasks.await(
                        recognizer().process(InputImage.fromBitmap(target, 0)),
                        timeout,
                        TimeUnit.SECONDS
                    )
                }.onFailure { Log.w(TAG, "OCR failed after ${timeout}s", it) }.getOrNull()
            } ?: return OcrResult.Unavailable
            modelLoaded.set(true)
            if (cancelled.get()) return OcrResult.Unavailable
            OcrResult.Read(extractRunsFromVisionText(visionText, target.width, target.height))
        } catch (t: Throwable) {
            Log.w(TAG, "OCR threw", t)
            OcrResult.Unavailable
        } finally {
            scaled?.recycle()
        }
    }

    /**
     * Recognizes positioned text runs on [bitmap] on a background thread.
     * Degrades cleanly to `emptyList()` when the engine is unavailable or [cancelled].
     *
     * Prefer [recognize] wherever the result is persisted.
     */
    fun recognizeTextRuns(
        context: Context?,
        bitmap: Bitmap,
        cancelled: AtomicBoolean = AtomicBoolean(false)
    ): List<PdfTextRun> = when (val r = recognize(bitmap, cancelled)) {
        is OcrResult.Read -> r.runs
        OcrResult.Unavailable -> emptyList()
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
