package com.supafile.app.util

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Writes uncaught exceptions to `SupaFile/crashes/SupaFile-Crash-Report.txt` (falling back
 * to app-private storage when shared storage permission is not yet granted).
 */
object CrashHandler {

    private const val TAG = "SupaFileCrash"
    const val REPORT_FILE_NAME = "SupaFile-Crash-Report.txt"
    private const val MAX_BREADCRUMBS = 40

    /** Rolling trail of what the user was doing, most recent last. */
    private val breadcrumbs = CopyOnWriteArrayList<String>()

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            var report: File? = null
            try {
                report = writeReport(app, thread, error)
            } catch (t: Throwable) {
                Log.e(TAG, "crash report failed", t)
            }
            if (report != null) Log.e(TAG, "crash written to ${report.absolutePath}")
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
        note("app started")
        // Clean up any legacy multi-file crash logs in the background on startup
        Thread {
            pruneLegacyReports(app)
        }.apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    /** Record a breadcrumb, e.g. note("tab=browse"). Never throws. */
    fun note(event: String) {
        try {
            if (breadcrumbs.size >= MAX_BREADCRUMBS) breadcrumbs.removeAt(0)
            breadcrumbs.add("${stamp("HH:mm:ss")}  $event")
        } catch (_: Throwable) {
        }
    }

    /** Folder where the single developer crash report lives. */
    fun crashDir(context: Context): File {
        val candidates = listOf(
            File(Environment.getExternalStorageDirectory(), "SupaFile/crashes"),
            File(context.getExternalFilesDir(null), "crashes"),
            File(context.filesDir, "crashes")
        )
        for (dir in candidates) {
            try {
                if (dir.exists() || dir.mkdirs()) {
                    if (dir.canWrite()) return dir
                }
            } catch (_: Throwable) {
            }
        }
        return File(context.filesDir, "crashes")
    }

    private fun pruneLegacyReports(context: Context) {
        try {
            val dir = crashDir(context)
            if (!dir.isDirectory) return
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name != REPORT_FILE_NAME &&
                    (f.name.startsWith("crash-") || f.name == "LATEST-CRASH.txt")
                ) {
                    runCatching { f.delete() }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun writeReport(context: Context, thread: Thread, error: Throwable): File? {
        val dir = crashDir(context)
        if (!dir.exists() && !dir.mkdirs()) return null

        pruneLegacyReports(context)

        val file = File(dir, REPORT_FILE_NAME)
        val text = buildReport(context, thread, error, file)
        file.writeText(text)
        return file
    }

    private fun buildReport(context: Context, thread: Thread, error: Throwable, reportFile: File): String {
        val stack = StringWriter()
        PrintWriter(stack).use { error.printStackTrace(it) }

        val version = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName} (${info.longVersionCode})"
        } catch (_: Throwable) {
            "unknown"
        }

        return buildString {
            appendLine("SupaFile Crash Report")
            appendLine("=====================")
            appendLine("Time      : ${stamp("yyyy-MM-dd HH:mm:ss")}")
            appendLine("App       : $version  ${context.packageName}")
            appendLine("Device    : ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android   : ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}, ${Build.DEVICE})")
            appendLine("Thread    : ${thread.name}")
            appendLine("Exception : ${error.javaClass.name}")
            appendLine("Message   : ${error.message ?: "(none)"}")
            appendLine("File      : ${reportFile.absolutePath}")
            appendLine()
            appendLine("Recent activity (oldest first)")
            appendLine("------------------------------")
            if (breadcrumbs.isEmpty()) appendLine("(none)") else breadcrumbs.forEach { appendLine(it) }
            appendLine()
            appendLine("Stack trace")
            appendLine("-----------")
            append(stack.toString())
        }
    }

    private fun stamp(pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).format(Date())
}

