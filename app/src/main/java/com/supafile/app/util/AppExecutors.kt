package com.supafile.app.util

import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared low-overhead background pools replacing ad-hoc `Thread {}` spawns so
 * budget quad-core devices never suffer thread-creation bursts or CPU contention.
 */
object AppExecutors {

    private val ioCount = AtomicInteger(1)
    private val viewerCount = AtomicInteger(1)

    /**
     * Dedicated 1-thread interactive worker for `< 5 ms` user-facing directory/category
     * Stage-1 listings so folder taps never queue behind background thumbnail/SQLite jobs.
     * Times out after 20s idle so it consumes 0 threads and 0% CPU at rest.
     */
    private val navPool = ThreadPoolExecutor(
        1,
        1,
        20L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { r ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
                try {
                    r.run()
                } catch (_: Throwable) {
                }
            }, "SupaNav").apply {
                isDaemon = true
            }
        }
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    /**
     * Dedicated display-priority interactive document/viewer worker so tapping an Office,
     * PDF, Markdown, CSV, or plain-text file starts parsing immediately with full interactive
     * CPU quota instead of queueing behind background thumbnail/metadata tasks.
     */
    private val viewerPool = ThreadPoolExecutor(
        1,
        2,
        20L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { r ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
                try {
                    r.run()
                } catch (_: Throwable) {
                }
            }, "SupaViewer-${viewerCount.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val ioPool = ThreadPoolExecutor(
        3,
        4,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { r ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                try {
                    r.run()
                } catch (_: Throwable) {
                }
            }, "SupaIO-${ioCount.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val indexPool = ThreadPoolExecutor(
        1,
        1,
        45L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { r ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST) }
                try {
                    r.run()
                } catch (_: Throwable) {
                }
            }, "SupaIndex").apply {
                isDaemon = true
            }
        }
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    /** Runs ultra-short interactive UI navigation reads (`dir.listFiles()`, cached lookups). */
    fun nav(task: () -> Unit) {
        navPool.execute(task)
    }

    /** Runs interactive document/viewer open pipelines at display thread priority. */
    fun viewer(task: () -> Unit) {
        viewerPool.execute(task)
    }

    /** Runs short/medium disk I/O or file operations on the bounded background pool. */
    fun io(task: () -> Unit) {
        ioPool.execute(task)
    }

    /** Runs low-priority background SQLite/FTS indexing on a single serial worker. */
    fun index(task: () -> Unit) {
        indexPool.execute(task)
    }

    /**
     * Structured cancellable scope for Fragments & Activity controllers without pulling in
     * `kotlinx-coroutines` runtime overhead. Cancels superseded or teardown work cleanly
     * and suppresses main-thread UI delivery once cancelled.
     */
    class TaskScope {
        private val generation = AtomicInteger(0)
        private val activeFutures = CopyOnWriteArraySet<Future<*>>()
        private val uiHandler by lazy(LazyThreadSafetyMode.NONE) { Handler(Looper.getMainLooper()) }

        /** Invalidates all pending UI callbacks and cancels running futures in this scope. */
        fun cancelAll() {
            generation.incrementAndGet()
            for (f in activeFutures) {
                f.cancel(false)
            }
            activeFutures.clear()
        }

        /**
         * Launches [work] on [ioPool] (cancelling any previous exclusive job when [cancelPrevious]
         * is true) and delivers the result on the Android main thread if still active.
         */
        fun <T> launchIo(
            cancelPrevious: Boolean = false,
            work: (cancelled: AtomicBoolean) -> T,
            onUiResult: (Result<T>) -> Unit
        ): AtomicBoolean {
            if (cancelPrevious) cancelAll()
            val snap = generation.get()
            val cancelled = AtomicBoolean(false)
            lateinit var futureRef: Future<*>
            futureRef = ioPool.submit {
                try {
                    if (cancelled.get() || generation.get() != snap) return@submit
                    val out = runCatching { work(cancelled) }
                    if (cancelled.get() || generation.get() != snap) return@submit
                    uiHandler.post {
                        if (!cancelled.get() && generation.get() == snap) {
                            onUiResult(out)
                        }
                    }
                } finally {
                    activeFutures.remove(futureRef)
                }
            }
            activeFutures.add(futureRef)
            return cancelled
        }
    }
}

