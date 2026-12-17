package com.supafile.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.TextUtils
import android.text.format.Formatter
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.ChipGroup
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.SortMode
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Installed Apps Manager with multi-select batch APK / Split-Bundle (`.apks`) Backup,
 * SupaBeam, and Share — zero special permissions, true `O(1)` package sizes.
 */
class AppsFragment : Fragment(), ListHost {

    data class AppEntry(
        val label: String,
        val packageName: String,
        val versionName: String,
        val sourceApkPath: String,
        val splitApkPaths: List<String>,
        val apkBytes: Long,
        val lastUpdated: Long
    ) {
        fun toVirtualItem(): FileItem = FileItem(
            name = label,
            path = "$APP_URI_PREFIX$packageName",
            isDirectory = false,
            size = apkBytes,
            lastModified = lastUpdated,
            extension = if (splitApkPaths.isNotEmpty()) "apks" else "apk"
        )
    }

    private lateinit var recycler: RecyclerView
    private lateinit var adapter: AppsAdapter
    private var allApps: List<AppEntry> = emptyList()
    private var visibleApps: List<AppEntry> = emptyList()
    private var selectedPkgs: MutableSet<String> = LinkedHashSet()
    private var lastRangeAnchorPkg: String? = null
    private var sortMode: SortMode = SortMode.SIZE
    private var sortAscending: Boolean = false
    private var query: String = ""
    private var loadGeneration: Int = 0
    private var packageReceiverRegistered: Boolean = false

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val pkg = intent.data?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return
            val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            if (action == Intent.ACTION_PACKAGE_REMOVED && !replacing) {
                sharedIconCache.remove(pkg)
                selectedPkgs.remove(pkg)
                val updated = allApps.filterNot { it.packageName == pkg }
                if (updated.size != allApps.size) {
                    allApps = updated
                    memoryCache = updated
                    applyFilterAndSort()
                    context?.applicationContext?.let { appCtx ->
                        AppExecutors.io { writeDiskSnapshot(appCtx, updated) }
                    }
                } else {
                    memoryCache = memoryCache?.filterNot { it.packageName == pkg }
                }
            } else if (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REPLACED) {
                sharedIconCache.remove(pkg)
                loadInstalledApps()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appCtx = requireContext().applicationContext
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        runCatching {
            ContextCompat.registerReceiver(appCtx, packageReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            packageReceiverRegistered = true
        }
    }

    override fun onDestroy() {
        if (packageReceiverRegistered) {
            packageReceiverRegistered = false
            context?.applicationContext?.let { appCtx ->
                runCatching { appCtx.unregisterReceiver(packageReceiver) }
            }
        }
        super.onDestroy()
    }

    fun cancelPendingWork() {
        loadGeneration++
    }

    override fun refresh() = loadInstalledApps()

    override fun scrollToTop() {
        if (::recycler.isInitialized) recycler.scrollToPosition(0)
    }

    fun setSearchQuery(next: String) {
        val trimmed = next.trim()
        if (trimmed == query) return
        query = trimmed
        applyFilterAndSort()
    }

    fun stepBack(): Boolean {
        if (query.isNotEmpty()) {
            query = ""
            applyFilterAndSort()
            return true
        }
        return false
    }

    fun openSortMenu(@Suppress("UNUSED_PARAMETER") anchor: View) {
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        val sheet = BottomSheetDialog(act)
        val panel = layoutInflater.inflate(R.layout.sheet_sort, null)
        sheet.setContentView(panel)
        SheetChrome.clearNavigationBar(panel)

        panel.findViewById<View>(R.id.chip_sort_date).visibility = View.GONE
        val modes = panel.findViewById<ChipGroup>(R.id.chips_sort_mode)
        modes.check(
            when (sortMode) {
                SortMode.NAME -> R.id.chip_sort_name
                else -> R.id.chip_sort_size
            }
        )

        val dirGroup = panel.findViewById<MaterialButtonToggleGroup>(R.id.group_sort_direction)
        dirGroup.check(if (sortAscending) R.id.btn_sort_asc else R.id.btn_sort_desc)

        fun persistSort() {
            act.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("apps_sort_mode", sortMode.name)
                .putBoolean("apps_sort_asc", sortAscending)
                .apply()
        }

        modes.setOnCheckedStateChangeListener { _, checked ->
            val next = when (checked.firstOrNull()) {
                R.id.chip_sort_name -> SortMode.NAME
                R.id.chip_sort_size -> SortMode.SIZE
                else -> return@setOnCheckedStateChangeListener
            }
            sortMode = next
            persistSort()
            applyFilterAndSort()
        }

        dirGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            sortAscending = checkedId == R.id.btn_sort_asc
            persistSort()
            applyFilterAndSort()
        }

        sheet.show()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d).roundToInt()

        val colorPrimary = ThemeHelper.resolveColor(ctx, "colorPrimary")
        val colorOnPrimary = ThemeHelper.resolveColor(ctx, "colorOnPrimary")
        val colorOnSurface = ThemeHelper.resolveColor(ctx, "colorOnSurface")
        val colorMuted = ThemeHelper.resolveColor(ctx, "colorOnSurfaceVariant")

        val uiSp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedSort = runCatching {
            SortMode.valueOf(uiSp.getString("apps_sort_mode", SortMode.SIZE.name).orEmpty())
        }.getOrDefault(SortMode.SIZE)
        sortMode = if (savedSort == SortMode.DATE) SortMode.SIZE else savedSort
        sortAscending = if (savedSort == SortMode.DATE) false else uiSp.getBoolean("apps_sort_asc", false)
        if (savedSort == SortMode.DATE) {
            uiSp.edit().putString("apps_sort_mode", sortMode.name).putBoolean("apps_sort_asc", sortAscending).apply()
        }

        adapter = AppsAdapter(
            colorPrimary = colorPrimary,
            colorOnPrimary = colorOnPrimary,
            colorOnSurface = colorOnSurface,
            colorMuted = colorMuted,
            onTap = ::onAppClicked,
            onLongTap = ::onAppLongPressed
        )

        val sidePad = dp(8f)
        val topPad = dp(4f)
        val barClearance = dp(80f)
        recycler = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            clipToPadding = false
            itemAnimator = null
            setItemViewCacheSize(18)
            setPadding(sidePad, topPad, sidePad, barClearance)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            adapter = this@AppsFragment.adapter
        }
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val bottom = barClearance + sys
            if (v.paddingBottom != bottom) v.setPadding(sidePad, topPad, sidePad, bottom)
            insets
        }

        val warm = memoryCache ?: readDiskSnapshot(ctx.applicationContext).also {
            if (it.isNotEmpty()) memoryCache = it
        }
        if (warm.isNotEmpty()) {
            allApps = warm
            applyFilterAndSort()
        }
        return recycler
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        recycler.requestApplyInsets()
    }

    override fun onResume() {
        super.onResume()
        loadInstalledApps()
    }

    private fun loadInstalledApps() {
        val ctx = context?.applicationContext ?: return
        val snap = ++loadGeneration
        AppExecutors.io {
            val fresh = scanUserApps(ctx) { snap != loadGeneration } ?: return@io
            memoryCache = fresh
            writeDiskSnapshot(ctx, fresh)
            activity?.runOnUiThread {
                if (!isAdded || view == null || snap != loadGeneration) return@runOnUiThread
                allApps = fresh
                applyFilterAndSort()
            }
        }
    }

    private fun applyFilterAndSort() {
        if (!::recycler.isInitialized) return
        val q = query.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            allApps
        } else {
            allApps.filter { app ->
                app.label.lowercase(Locale.ROOT).contains(q) ||
                    app.packageName.lowercase(Locale.ROOT).contains(q)
            }
        }
        val comparator = Comparator<AppEntry> { a, b ->
            val cmp = when (sortMode) {
                SortMode.NAME ->
                    a.label.lowercase(Locale.ROOT).compareTo(b.label.lowercase(Locale.ROOT))
                SortMode.DATE, SortMode.SIZE -> a.apkBytes.compareTo(b.apkBytes)
            }
            if (cmp != 0) (if (sortAscending) cmp else -cmp)
            else a.label.lowercase(Locale.ROOT).compareTo(b.label.lowercase(Locale.ROOT))
        }
        visibleApps = filtered.sortedWith(comparator)
        val validPkgs = visibleApps.mapTo(HashSet(visibleApps.size)) { it.packageName }
        val prevSelCount = selectedPkgs.size
        selectedPkgs.retainAll(validPkgs)
        if (selectedPkgs.isEmpty()) lastRangeAnchorPkg = null
        adapter.setSelected(selectedPkgs.toSet())
        adapter.submit(visibleApps)
        if (prevSelCount != selectedPkgs.size) {
            (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.TAP)
        }
    }

    // =========================================================================
    // ListHost Multi-Select & Batch Actions
    // =========================================================================

    private fun onAppClicked(app: AppEntry) {
        if (selectedPkgs.isNotEmpty()) {
            toggleSelect(app)
            return
        }
        showAppSheet(app)
    }

    private fun onAppLongPressed(app: AppEntry) {
        val anchorPkg = lastRangeAnchorPkg
        if (selectedPkgs.isNotEmpty() && anchorPkg != null && anchorPkg != app.packageName) {
            val fromIdx = visibleApps.indexOfFirst { it.packageName == anchorPkg }
            val toIdx = visibleApps.indexOfFirst { it.packageName == app.packageName }
            if (fromIdx >= 0 && toIdx >= 0) {
                for (i in min(fromIdx, toIdx)..max(fromIdx, toIdx)) {
                    selectedPkgs.add(visibleApps[i].packageName)
                }
                lastRangeAnchorPkg = app.packageName
                adapter.setSelected(selectedPkgs.toSet())
                (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.TAP)
                return
            }
        }
        toggleSelect(app)
    }

    private fun toggleSelect(app: AppEntry) {
        if (!selectedPkgs.remove(app.packageName)) {
            selectedPkgs.add(app.packageName)
            lastRangeAnchorPkg = app.packageName
        }
        if (selectedPkgs.isEmpty()) lastRangeAnchorPkg = null
        adapter.setSelected(selectedPkgs.toSet())
        (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.TAP)
    }

    override fun clearSelection() {
        if (selectedPkgs.isEmpty()) return
        selectedPkgs.clear()
        lastRangeAnchorPkg = null
        if (::adapter.isInitialized) adapter.setSelected(emptySet())
    }

    private fun selectedEntries(): List<AppEntry> =
        visibleApps.filter { selectedPkgs.contains(it.packageName) }

    override fun selectedItems(): List<FileItem> =
        selectedEntries().map { it.toVirtualItem() }

    override fun selectAll() {
        if (visibleApps.isEmpty()) return
        selectedPkgs = visibleApps.mapTo(LinkedHashSet(visibleApps.size)) { it.packageName }
        lastRangeAnchorPkg = visibleApps.lastOrNull()?.packageName
        adapter.setSelected(selectedPkgs.toSet())
        (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.ALL)
    }

    override fun selectSimilar(): Int = 0

    fun backupSelected() {
        val act = activity as? MainActivity ?: return
        val chosen = selectedEntries()
        if (chosen.isEmpty()) return
        act.endSelection()
        if (chosen.size == 1) {
            backupAppToDownloads(act, chosen[0])
            return
        }
        val task = act.startTask(
            title = getString(R.string.apps_action_backup_apk),
            iconRes = R.drawable.ic_download,
            indeterminate = false
        )
        AppExecutors.io {
            val outDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SupaFile_APKs"
            ).apply { mkdirs() }
            var saved = 0
            chosen.forEachIndexed { idx, app ->
                task.update((idx * 100) / chosen.size, app.label)
                val dest = FileUtils.uniqueFile(File(outDir, buildExportFileName(app)))
                if (packageAppToFile(app, dest)) saved++
            }
            if (saved > 0) Repo.indexDirectory(act.applicationContext, outDir)
            task.finish()
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                if (saved > 0) {
                    Notify.show(
                        context = act,
                        message = "Saved $saved app package(s) to Downloads/SupaFile_APKs",
                        actionLabel = getString(R.string.action_open),
                        iconRes = R.drawable.ic_download
                    ) {
                        act.openPathInBrowser(outDir.absolutePath)
                    }
                } else {
                    Notify.show(act, "Could not export app packages", error = true)
                }
            }
        }
    }

    fun beamSelected() {
        val act = activity as? MainActivity ?: return
        val chosen = selectedEntries()
        if (chosen.isEmpty()) return
        act.endSelection()
        stageAppPackages(act, chosen) { files ->
            WifiTransferSheet.show(act, initialSelection = files.map { FileItem.fromFile(it) })
        }
    }

    fun shareSelected() {
        val act = activity as? MainActivity ?: return
        val chosen = selectedEntries()
        if (chosen.isEmpty()) return
        act.endSelection()
        stageAppPackages(act, chosen) { files ->
            if (!FileOps.shareFiles(act, files)) {
                Notify.show(act, getString(R.string.msg_no_app_can_open_this_file), error = true)
            }
        }
    }

    fun uninstallSelected() {
        val act = activity as? MainActivity ?: return
        val chosen = selectedEntries()
        if (chosen.isEmpty()) return
        act.endSelection()
        for (app in chosen) {
            runCatching {
                act.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}")))
            }
        }
    }

    fun showSelectedInfo() {
        val act = activity as? MainActivity ?: return
        val chosen = selectedEntries()
        if (chosen.isEmpty()) return
        if (chosen.size == 1) {
            val pkg = chosen[0].packageName
            act.endSelection()
            runCatching {
                act.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                )
            }
            return
        }
        val bundles = chosen.count { it.splitApkPaths.isNotEmpty() }
        val totalBytes = chosen.sumOf { it.apkBytes }
        val body = buildString {
            appendLine("Selected:     ${chosen.size} apps ($bundles split bundle(s))")
            append("Package size: ${FileUtils.formatSize(totalBytes)}")
        }
        DialogCard.panel(
            act,
            resources.getQuantityString(R.plurals.msg_selected_items, chosen.size, chosen.size),
            body
        )
    }

    // =========================================================================
    // Single-App Sheet & APK / `.apks` Packaging
    // =========================================================================

    private fun showAppSheet(app: AppEntry) {
        val act = activity as? MainActivity ?: return
        val isSplit = app.splitApkPaths.isNotEmpty()
        val backupTitle = getString(
            if (isSplit) R.string.apps_action_backup_bundle else R.string.apps_action_backup_apk
        )
        val totalFmt = Formatter.formatFileSize(act, app.apkBytes)
        val sheetHeader = "${app.label} · v${app.versionName} ($totalFmt)"
        val entries = buildList {
            add(
                SheetMenu.Entry(backupTitle, R.drawable.ic_download) {
                    backupAppToDownloads(act, app)
                }
            )
            add(
                SheetMenu.Entry(getString(R.string.wifi_transfer_title), R.drawable.ic_supabeam) {
                    stageAppPackages(act, listOf(app)) { files ->
                        WifiTransferSheet.show(act, initialSelection = files.map { FileItem.fromFile(it) })
                    }
                }
            )
            add(
                SheetMenu.Entry(getString(R.string.apps_action_share_apk), R.drawable.ic_share) {
                    stageAppPackages(act, listOf(app)) { files ->
                        if (!FileOps.shareFiles(act, files)) {
                            Notify.show(act, getString(R.string.msg_no_app_can_open_this_file), error = true)
                        }
                    }
                }
            )
            val extRoot = FileUtils.internalRoot()
            val browsableAppDir = listOf(
                File(extRoot, "Android/media/${app.packageName}"),
                File(extRoot, "Android/obb/${app.packageName}")
            ).firstOrNull { d -> d.isDirectory && !d.list().isNullOrEmpty() }
            if (browsableAppDir != null) {
                add(
                    SheetMenu.Entry("Open app folder", R.drawable.ic_folder) {
                        act.openPathInBrowser(browsableAppDir.absolutePath)
                    }
                )
            }
            val launchIntent = act.packageManager.getLaunchIntentForPackage(app.packageName)
            if (launchIntent != null) {
                add(
                    SheetMenu.Entry(getString(R.string.action_open), R.drawable.ic_open) {
                        runCatching { act.startActivity(launchIntent) }
                    }
                )
            }
            add(
                SheetMenu.Entry(getString(R.string.apps_action_system_info), R.drawable.ic_info) {
                    runCatching {
                        act.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
                        )
                    }
                }
            )
            add(
                SheetMenu.Entry(getString(R.string.apps_action_uninstall), R.drawable.ic_delete) {
                    runCatching {
                        act.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}")))
                    }
                }
            )
        }
        SheetMenu.show(act, sheetHeader, entries)
    }

    private fun buildExportFileName(app: AppEntry): String {
        val cleanLabel = FileOps.sanitizeName(app.label).ifEmpty { app.packageName }
        val cleanVer = FileOps.sanitizeName(app.versionName).ifEmpty { "1" }
        val ext = if (app.splitApkPaths.any { File(it).isFile }) "apks" else "apk"
        return "${cleanLabel}_v${cleanVer}.$ext"
    }

    private fun packageAppToFile(app: AppEntry, dest: File): Boolean = runCatching {
        val src = File(app.sourceApkPath)
        if (!src.isFile) return false
        val splits = app.splitApkPaths.map { File(it) }.filter { it.isFile }
        if (splits.isEmpty()) {
            FileInputStream(src).channel.use { inCh ->
                FileOutputStream(dest).channel.use { outCh ->
                    var pos = 0L
                    val len = src.length()
                    while (pos < len) {
                        val n = inCh.transferTo(pos, minOf(4L * 1024 * 1024, len - pos), outCh)
                        if (n <= 0L) break
                        pos += n
                    }
                }
            }
        } else {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(dest), 128 * 1024)).use { zos ->
                zos.setLevel(Deflater.BEST_SPEED)
                val allApks = listOf(src) + splits
                val buf = ByteArray(128 * 1024)
                val usedNames = HashSet<String>()
                allApks.forEachIndexed { idx, apkFile ->
                    val rawName = if (idx == 0) "base.apk" else apkFile.name
                    val entryName = if (usedNames.add(rawName)) rawName else "split_${idx}_$rawName"
                    zos.putNextEntry(ZipEntry(entryName))
                    BufferedInputStream(FileInputStream(apkFile), 128 * 1024).use { ins ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            zos.write(buf, 0, n)
                        }
                    }
                    zos.closeEntry()
                }
            }
        }
        dest.isFile && dest.length() > 0L
    }.getOrDefault(false)

    private fun stageAppPackages(act: MainActivity, apps: List<AppEntry>, onReady: (List<File>) -> Unit) {
        val task = if (apps.size > 1) {
            act.startTask(
                title = "Preparing ${apps.size} app packages…",
                iconRes = R.drawable.ic_supabeam,
                indeterminate = false
            )
        } else null
        AppExecutors.io {
            val stageDir = File(act.cacheDir, "shared_apks").apply { mkdirs() }
            val now = System.currentTimeMillis()
            stageDir.listFiles()?.forEach { old ->
                if (now - old.lastModified() > 20L * 60L * 1000L) runCatching { old.delete() }
            }
            val outFiles = ArrayList<File>(apps.size)
            apps.forEachIndexed { idx, app ->
                task?.update((idx * 100) / apps.size, app.label)
                val dest = File(stageDir, buildExportFileName(app))
                if (dest.exists()) runCatching { dest.delete() }
                if (packageAppToFile(app, dest)) outFiles.add(dest)
            }
            task?.finish()
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                if (outFiles.isEmpty()) {
                    Notify.show(act, "Could not export app package", error = true)
                    return@runOnUiThread
                }
                onReady(outFiles)
            }
        }
    }

    private fun backupAppToDownloads(act: MainActivity, app: AppEntry) {
        AppExecutors.io {
            val outDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SupaFile_APKs"
            ).apply { mkdirs() }
            val dest = FileUtils.uniqueFile(File(outDir, buildExportFileName(app)))
            val ok = packageAppToFile(app, dest)
            if (ok) Repo.indexDirectory(act.applicationContext, outDir)
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                if (ok) {
                    Notify.show(
                        context = act,
                        message = getString(R.string.apps_backup_saved, dest.name),
                        actionLabel = getString(R.string.action_open),
                        iconRes = R.drawable.ic_download
                    ) {
                        act.openPathInBrowser(outDir.absolutePath)
                    }
                } else {
                    Notify.show(act, "Could not export app package", error = true)
                }
            }
        }
    }

    private class AppsAdapter(
        private val colorPrimary: Int,
        private val colorOnPrimary: Int,
        private val colorOnSurface: Int,
        private val colorMuted: Int,
        private val onTap: (AppEntry) -> Unit,
        private val onLongTap: (AppEntry) -> Unit
    ) : RecyclerView.Adapter<AppsAdapter.VH>() {

        private var items: List<AppEntry> = emptyList()
        private var selectedPkgs: Set<String> = emptySet()

        fun setSelected(next: Set<String>) {
            if (selectedPkgs == next) return
            val changed = (selectedPkgs - next) + (next - selectedPkgs)
            selectedPkgs = next
            for (pkg in changed) {
                val idx = items.indexOfFirst { it.packageName == pkg }
                if (idx >= 0) notifyItemChanged(idx)
            }
        }

        fun submit(next: List<AppEntry>) {
            val prev = items
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = prev.size
                override fun getNewListSize(): Int = next.size
                override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                    prev[oldPos].packageName == next[newPos].packageName
                override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                    prev[oldPos] == next[newPos]
            })
            items = next
            diff.dispatchUpdatesTo(this)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val d = ctx.resources.displayMetrics.density
            fun dp(v: Float): Int = (v * d).roundToInt()

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(2f) }
            }
            val iconWrap = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(42f), dp(42f)).apply { marginEnd = dp(12f) }
            }
            val icon = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val checkBadge = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(colorOnPrimary)
                val pad = dp(3f)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colorPrimary)
                }
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.BOTTOM or Gravity.END)
            }
            iconWrap.addView(icon)
            iconWrap.addView(checkBadge)

            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(ctx).apply {
                setTextColor(colorOnSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val sub = TextView(ctx).apply {
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(title)
            col.addView(sub)

            val pill = TextView(ctx).apply {
                setTextColor(colorPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8f) }
                background = GradientDrawable().apply {
                    cornerRadius = dp(99f).toFloat()
                    setColor(ColorUtils.setAlphaComponent(colorPrimary, 28))
                }
            }
            row.addView(iconWrap)
            row.addView(col)
            row.addView(pill)
            return VH(row, icon, checkBadge, title, sub, pill)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ctx = holder.itemView.context
            val app = items[position]
            val selected = selectedPkgs.contains(app.packageName)
            holder.title.text = app.label
            val splitHint = if (app.splitApkPaths.isNotEmpty()) " · Bundle" else ""
            holder.sub.text = "v${app.versionName}$splitHint · ${app.packageName}"
            holder.pill.text = Formatter.formatFileSize(ctx, app.apkBytes)
            holder.checkBadge.visibility = if (selected) View.VISIBLE else View.GONE

            if (selected) {
                val d = ctx.resources.displayMetrics.density
                holder.itemView.background = GradientDrawable().apply {
                    cornerRadius = 16f * d
                    setColor(ColorUtils.setAlphaComponent(colorPrimary, 30))
                }
            } else {
                holder.itemView.setBackgroundResource(R.drawable.bg_row)
            }

            holder.itemView.tag = app.packageName
            val cached = sharedIconCache.get(app.packageName)
            if (cached != null) {
                holder.icon.setImageDrawable(cached)
            } else {
                holder.icon.setImageResource(R.drawable.ic_file_apk)
                val pm = ctx.packageManager
                AppExecutors.io {
                    val dr = runCatching { pm.getApplicationIcon(app.packageName) }.getOrNull()
                    if (dr != null) {
                        sharedIconCache.put(app.packageName, dr)
                        holder.itemView.post {
                            if (holder.itemView.tag == app.packageName) {
                                holder.icon.setImageDrawable(dr)
                            }
                        }
                    }
                }
            }
            holder.itemView.setOnClickListener { onTap(app) }
            holder.itemView.setOnLongClickListener { onLongTap(app); true }
        }

        override fun getItemCount(): Int = items.size

        class VH(
            root: View,
            val icon: ImageView,
            val checkBadge: ImageView,
            val title: TextView,
            val sub: TextView,
            val pill: TextView
        ) : RecyclerView.ViewHolder(root)
    }

    companion object {
        const val APP_URI_PREFIX = "app://"
        private const val PREFS_NAME = "supafile_apps_ui"
        private const val SNAPSHOT_FILE = "installed_user_apps_v4.tsv"

        @Volatile
        private var memoryCache: List<AppEntry>? = null

        val sharedIconCache = LruCache<String, Drawable>(96)

        fun prewarm(context: Context) {
            val appCtx = context.applicationContext
            if (memoryCache == null) {
                val disk = readDiskSnapshot(appCtx)
                if (disk.isNotEmpty()) memoryCache = disk
            }
            val fresh = scanUserApps(appCtx) { false } ?: return
            memoryCache = fresh
            writeDiskSnapshot(appCtx, fresh)
        }

        private fun scanUserApps(context: Context, isCancelled: () -> Boolean): List<AppEntry>? {
            val pm = context.packageManager
            val installed = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
            val out = ArrayList<AppEntry>(installed.size)

            for (ai in installed) {
                if (isCancelled()) return null
                if ((ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0) continue
                if (ai.packageName == context.packageName) continue
                val apkPath = ai.sourceDir ?: continue
                val apkFile = File(apkPath)
                val splits = ai.splitSourceDirs?.filter { it.isNotEmpty() }.orEmpty()
                val pkgInfo = runCatching { pm.getPackageInfo(ai.packageName, 0) }.getOrNull()
                val label = runCatching { pm.getApplicationLabel(ai).toString() }
                    .getOrDefault(ai.packageName)

                var apkBytes = apkFile.length().coerceAtLeast(0L)
                for (sp in splits) apkBytes += File(sp).length().coerceAtLeast(0L)

                out.add(
                    AppEntry(
                        label = label,
                        packageName = ai.packageName,
                        versionName = pkgInfo?.versionName.orEmpty().ifEmpty { "1.0" },
                        sourceApkPath = apkPath,
                        splitApkPaths = splits,
                        apkBytes = apkBytes,
                        lastUpdated = pkgInfo?.lastUpdateTime ?: apkFile.lastModified()
                    )
                )
            }
            return out
        }

        private fun writeDiskSnapshot(context: Context, list: List<AppEntry>) = runCatching {
            val sb = StringBuilder(list.size * 96)
            for (e in list) {
                sb.append(e.label.replace('\t', ' ').replace('\n', ' ')).append('\t')
                    .append(e.packageName).append('\t')
                    .append(e.versionName.replace('\t', ' ')).append('\t')
                    .append(e.sourceApkPath).append('\t')
                    .append(e.splitApkPaths.joinToString("|")).append('\t')
                    .append(e.apkBytes).append('\t')
                    .append(e.lastUpdated).append('\n')
            }
            File(context.cacheDir, SNAPSHOT_FILE).writeText(sb.toString(), StandardCharsets.UTF_8)
        }

        private fun readDiskSnapshot(context: Context): List<AppEntry> = runCatching {
            val f = File(context.cacheDir, SNAPSHOT_FILE)
            if (!f.isFile) return emptyList()
            val out = ArrayList<AppEntry>()
            f.forEachLine(StandardCharsets.UTF_8) { line ->
                val p = line.split('\t')
                if (p.size >= 7) {
                    out.add(
                        AppEntry(
                            label = p[0],
                            packageName = p[1],
                            versionName = p[2],
                            sourceApkPath = p[3],
                            splitApkPaths = if (p[4].isEmpty()) emptyList() else p[4].split('|'),
                            apkBytes = p[5].toLongOrNull() ?: 0L,
                            lastUpdated = p[6].toLongOrNull() ?: 0L
                        )
                    )
                }
            }
            out
        }.getOrDefault(emptyList())
    }
}

