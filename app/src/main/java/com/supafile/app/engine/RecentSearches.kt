package com.supafile.app.engine

import android.content.Context
import org.json.JSONArray
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Remembers search terms the user actually committed to — not every keystroke.
 *
 * A search is only recorded when it produced something the user acted on (opened a
 * result), when the IME search key was pressed, or when a type chip was switched
 * with a non-blank query. Typing and deleting never record, so "inv", "invo", and
 * "invoi" can no longer crowd out the real query.
 *
 * Queries are skipped while a locked folder is the only reason they matched, so the
 * history cannot leak folder names onto the search screen.
 */
object RecentSearches {

    private const val PREFS_NAME = "supafile_reading_hub"
    private const val KEY_QUERIES = "search_queries_v1"

    const val MAX_ITEMS = 8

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

    /** Most recent first, already deduplicated and capped. */
    @Synchronized
    fun queries(context: Context): List<String> = readQueries(context)

    @Synchronized
    fun isEmpty(context: Context): Boolean = readQueries(context).isEmpty()

    /**
     * Records [query] as the newest search. Re-searching an existing term moves it to
     * the top instead of adding a duplicate. Blank and very short queries are ignored.
     */
    @Synchronized
    fun record(context: Context, query: String) {
        val clean = query.trim().replace(Regex("\\s+"), " ")
        if (clean.length < 2) return
        val app = context.applicationContext
        val list = readQueries(app).toMutableList()
        list.removeAll { it.equals(clean, ignoreCase = true) }
        list.add(0, clean)
        writeQueries(app, list.take(MAX_ITEMS))
        notifyChanged()
    }

    @Synchronized
    fun remove(context: Context, query: String) {
        val app = context.applicationContext
        val list = readQueries(app).toMutableList()
        if (list.removeAll { it.equals(query, ignoreCase = true) }) {
            writeQueries(app, list)
            notifyChanged()
        }
    }

    @Synchronized
    fun clear(context: Context) {
        val app = context.applicationContext
        if (readQueries(app).isEmpty()) return
        writeQueries(app, emptyList())
        notifyChanged()
    }

    private fun readQueries(context: Context): List<String> {
        val raw = store(context).getString(KEY_QUERIES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val q = arr.optString(i)
                if (q.isNotBlank()) out.add(q)
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeQueries(context: Context, queries: List<String>) {
        val arr = JSONArray()
        queries.forEach { arr.put(it) }
        store(context).edit().putString(KEY_QUERIES, arr.toString()).apply()
    }
}
