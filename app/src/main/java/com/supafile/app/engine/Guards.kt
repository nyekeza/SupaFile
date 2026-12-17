package com.supafile.app.engine

import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import java.io.File

/**
 * Lightweight live folder watcher with 450 ms debounce so rapid file operations
 * trigger only a single refresh.
 */
class DirWatcher(
    private val dir: File,
    private val onChange: (String) -> Unit
) {
    @Suppress("DEPRECATION")
    private var observer: FileObserver? = null
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null

    fun start() {
        stop()
        if (!dir.isDirectory) return
        @Suppress("DEPRECATION")
        observer = object : FileObserver(dir.absolutePath, ALL_EVENTS) {
            override fun onEvent(event: Int, path: String?) {
                val mask = event and ALL_EVENTS
                val interesting = (mask and (CREATE or DELETE or MOVED_FROM or MOVED_TO or CLOSE_WRITE)) != 0
                if (!interesting) return
                handler.post {
                    pending?.let { handler.removeCallbacks(it) }
                    val task = Runnable { onChange(path ?: "") }
                    pending = task
                    handler.postDelayed(task, 450)
                }
            }
        }.also { runCatching { it.startWatching() } }
    }

    fun stop() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
        runCatching { observer?.stopWatching() }
        observer = null
    }
}

