package com.supafile.app.engine

import android.content.Context
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Persistent holding shelf ("Drop Basket") for gathering files from viewers, incoming feeds,
 * or folders before beaming, vaulting, zipping, or sharing them together in one step.
 */
object DropBasket {

    private const val PREFS_NAME = "supafile_drop_basket"
    private const val KEY_PATHS = "basket_paths_v1"
    private const val STAGED_DIR = "drop_basket_staged"

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        for (l in listeners) runCatching { l() }
    }

    private fun store(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun stagedRoot(context: Context): File =
        File(context.applicationContext.filesDir, STAGED_DIR).also { it.mkdirs() }

    @Synchronized
    fun items(context: Context): List<FileItem> {
        val raw = readPaths(context)
        if (raw.isEmpty()) return emptyList()
        val alive = ArrayList<FileItem>(raw.size)
        val keptPaths = ArrayList<String>(raw.size)
        for (p in raw) {
            val f = File(p)
            if (f.exists() && !FileOps.isPendingOrTrashedName(f.name)) {
                alive.add(FileItem.fromFile(f))
                keptPaths.add(p)
            }
        }
        if (keptPaths.size != raw.size) {
            writePaths(context, keptPaths)
        }
        return alive
    }

    @Synchronized
    fun count(context: Context): Int = items(context).size

    @Synchronized
    fun contains(context: Context, path: String): Boolean =
        readPaths(context).contains(path)

    /**
     * Adds [candidates] to the Drop Basket. Temporary cache files (e.g. opened directly from
     * Gmail or WhatsApp) are copied into private basket storage so they remain valid until cleared.
     */
    @Synchronized
    fun add(context: Context, candidates: List<FileItem>): Int {
        if (candidates.isEmpty()) return 0
        val app = context.applicationContext
        val cachePrefix = app.cacheDir.absolutePath
        val current = readPaths(app).toMutableList()
        var added = 0
        for (item in candidates) {
            if (item.path.startsWith("archive://")) continue
            val src = File(item.path)
            if (!src.exists()) continue
            val resolvedFile = if (src.isFile && src.absolutePath.startsWith(cachePrefix)) {
                persistCacheCopy(app, src, item.name) ?: continue
            } else {
                src
            }
            val abs = resolvedFile.absolutePath
            if (!current.contains(abs)) {
                current.add(abs)
                added++
            }
        }
        if (added > 0) {
            writePaths(app, current)
            notifyChanged()
        }
        return added
    }

    @Synchronized
    fun remove(context: Context, path: String) {
        val app = context.applicationContext
        val current = readPaths(app).toMutableList()
        if (current.remove(path)) {
            cleanupStagedIfOwned(app, path)
            writePaths(app, current)
            notifyChanged()
        }
    }

    @Synchronized
    fun forgetPaths(context: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val app = context.applicationContext
        val prefixes = paths.map { it.trimEnd('/') }
        val current = readPaths(app)
        val kept = current.filterNot { candidate ->
            prefixes.any { p -> candidate == p || candidate.startsWith("$p/") }
        }
        if (kept.size != current.size) {
            for (removed in current - kept.toSet()) cleanupStagedIfOwned(app, removed)
            writePaths(app, kept)
            notifyChanged()
        }
    }

    @Synchronized
    fun relocatePaths(context: Context, renames: List<Pair<String, String>>) {
        if (renames.isEmpty()) return
        val current = readPaths(context)
        var changed = false
        val mapped = current.map { p ->
            val next = FileUtils.relocatePath(p, renames)
            if (next != p) changed = true
            next
        }.distinct()
        if (changed) {
            writePaths(context, mapped)
            notifyChanged()
        }
    }

    @Synchronized
    fun clear(context: Context) {
        val app = context.applicationContext
        writePaths(app, emptyList())
        runCatching { stagedRoot(app).deleteRecursively() }
        notifyChanged()
    }

    private fun persistCacheCopy(context: Context, src: File, preferredName: String): File? = runCatching {
        val dir = stagedRoot(context)
        val cleanName = FileOps.sanitizeName(preferredName.ifBlank { src.name }).ifBlank { "shared_file" }
        var dest = File(dir, cleanName)
        var n = 2
        while (dest.exists()) {
            val dot = cleanName.lastIndexOf('.')
            dest = if (dot > 0) {
                File(dir, "${cleanName.substring(0, dot)} ($n)${cleanName.substring(dot)}")
            } else {
                File(dir, "$cleanName ($n)")
            }
            n++
        }
        FileInputStream(src).use { input ->
            FileOutputStream(dest).use { output -> input.copyTo(output, 64 * 1024) }
        }
        dest
    }.getOrNull()

    private fun cleanupStagedIfOwned(context: Context, path: String) {
        val rootAbs = stagedRoot(context).absolutePath
        if (path.startsWith(rootAbs)) {
            runCatching { File(path).delete() }
        }
    }

    private fun readPaths(context: Context): List<String> {
        val raw = store(context).getString(KEY_PATHS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val p = arr.optString(i)
                if (p.isNotBlank()) out.add(p)
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writePaths(context: Context, paths: List<String>) {
        val arr = JSONArray()
        paths.forEach { arr.put(it) }
        store(context).edit().putString(KEY_PATHS, arr.toString()).apply()
    }
}

