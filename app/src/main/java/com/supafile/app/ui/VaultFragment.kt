package com.supafile.app.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.VaultBackup
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.SortMode
import com.supafile.app.model.ViewMode
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.BiometricAuth
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hardware-encrypted Private SupaVault workspace integrated cleanly with SupaFile:
 *  - Shared [FileAdapter], [ListHost] selection, top-bar Search / Sort / View / 1-tap Lock,
 *    direct `+` FAB (`Add files` & `New folder`), virtual folders, and 0 ms media streaming.
 */
class VaultFragment : Fragment(), ListHost {

    private lateinit var recycler: RecyclerView
    private lateinit var emptyBox: LinearLayout
    private lateinit var emptyTitle: TextView
    private lateinit var emptyBody: TextView
    private lateinit var breadcrumbScroll: HorizontalScrollView
    private lateinit var breadcrumbRow: LinearLayout

    private val adapter = FileAdapter(
        onClick = { item -> onItemClicked(item) },
        onLongClick = { item -> onItemLongClicked(item) },
        onShare = { item -> (activity as? MainActivity)?.shareSelection(listOf(item)) }
    )

    private var allEntries: List<VaultManager.Entry> = emptyList()
    private var entriesById: Map<String, VaultManager.Entry> = emptyMap()
    private var foldersByVirtualPath: Map<String, VaultManager.VirtualFolder> = emptyMap()
    private var visibleItems: List<FileItem> = emptyList()

    private var selectedPaths: MutableSet<String> = LinkedHashSet()
    private var lastRangeAnchorPath: String? = null

    private var currentVaultFolder: String = ""
    private var searchQuery: String = ""
    private var sortMode: SortMode = SortMode.DATE
    private var sortAscending: Boolean = false
    private var viewMode: ViewMode = ViewMode.GRID

    private var loadGeneration: Int = 0
    private var hasLoadedOnce: Boolean = false
    private var firstResume: Boolean = true

    private val viewReady: Boolean
        get() = isAdded && view != null && ::recycler.isInitialized

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sp = requireContext().getSharedPreferences(VAULT_UI_PREFS, Context.MODE_PRIVATE)
        sortMode = runCatching {
            SortMode.valueOf(sp.getString("vault_sort_mode", SortMode.DATE.name).orEmpty())
        }.getOrDefault(SortMode.DATE)
        sortAscending = sp.getBoolean("vault_sort_asc", false)
        currentVaultFolder = savedInstanceState?.getString("vault_folder").orEmpty()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("vault_folder", currentVaultFolder)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).roundToInt()

        val colorOnSurface = ThemeHelper.resolveColor(ctx, "colorOnSurface")
        val colorMuted = ThemeHelper.resolveColor(ctx, "colorOnSurfaceVariant")
        val colorOnSecondaryContainer = ThemeHelper.resolveColor(ctx, "colorOnSecondaryContainer")

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        breadcrumbScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(12f), dp(2f), dp(12f), dp(4f))
            visibility = View.GONE
        }
        breadcrumbRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        breadcrumbScroll.addView(breadcrumbRow)
        root.addView(breadcrumbScroll)

        val frame = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val sidePad = dp(8f)
        val topPad = dp(4f)
        val barClearance = dp(92f)
        recycler = RecyclerView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            clipToPadding = false
            setPadding(sidePad, topPad, sidePad, barClearance)
            setHasFixedSize(true)
            setItemViewCacheSize(24)
            recycledViewPool.setMaxRecycledViews(0, 18)
            recycledViewPool.setMaxRecycledViews(1, 18)
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
            itemAnimator = null
        }
        ViewCompat.setOnApplyWindowInsetsListener(recycler) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val bottom = barClearance + sys
            if (v.paddingBottom != bottom) v.setPadding(sidePad, topPad, sidePad, bottom)
            insets
        }
        frame.addView(recycler)
        BottomChromeAutoHide.attach(this, recycler)

        emptyBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(32f), dp(32f), dp(32f), dp(32f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_shield)
                setBackgroundResource(R.drawable.bg_sheet_circle)
                setColorFilter(colorOnSecondaryContainer)
                setPadding(dp(18f), dp(18f), dp(18f), dp(18f))
                layoutParams = LinearLayout.LayoutParams(dp(64f), dp(64f))
            })
            emptyTitle = TextView(ctx).apply {
                text = ctx.getString(R.string.vault_empty_title)
                setTextColor(colorOnSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(16f) }
            }
            addView(emptyTitle)
            emptyBody = TextView(ctx).apply {
                text = ctx.getString(R.string.vault_empty_body)
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                maxWidth = dp(280f)
                setLineSpacing(dp(2f).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8f) }
            }
            addView(emptyBody)
        }
        frame.addView(emptyBox)
        root.addView(frame)
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        syncAdapterPrefs()
        applyLayoutManager()
        recycler.adapter = adapter
        recycler.requestApplyInsets()

        FastScroller.attach(recycler) { pos ->
            if (recycler.adapter !== adapter) null
            else {
                val item = adapter.items.getOrNull(pos)
                if (item == null) null
                else when (sortMode) {
                    SortMode.SIZE -> {
                        val sz = if (item.isDirectory) adapter.folderSizes[item.path] ?: 0L else item.size
                        FileUtils.formatSize(sz)
                    }
                    SortMode.DATE -> item.formattedDate()
                    SortMode.NAME -> item.name.firstOrNull()?.uppercaseChar()?.toString() ?: "#"
                }
            }
        }

        val warm = VaultManager.peekEntries()
        if (warm != null) {
            hasLoadedOnce = true
            bindLoadedEntries(warm)
        } else {
            refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        VaultManager.launchingInternalVaultViewer = false
        if (firstResume) {
            firstResume = false
            return
        }
        val warm = VaultManager.peekEntries()
        if (warm != null && warm !== allEntries) {
            hasLoadedOnce = true
            bindLoadedEntries(warm)
        } else if (!hasLoadedOnce) {
            refresh()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && viewReady) {
            applyViewSettings()
            refresh()
        }
    }

    override fun onDestroyView() {
        val appCtx = context?.applicationContext
        if (appCtx != null && !VaultManager.launchingInternalVaultViewer) {
            AppExecutors.io { VaultManager.wipeSessionTempFiles(appCtx) }
        }
        super.onDestroyView()
    }

    fun cancelPendingWork() {
        loadGeneration++
    }

    fun setSearchQuery(query: String) {
        val trimmed = query.trim()
        if (trimmed == searchQuery) return
        searchQuery = trimmed
        if (viewReady) renderVisibleItems()
    }

    fun stepBack(): Boolean {
        if (!viewReady) return false
        if (searchQuery.isNotEmpty()) {
            searchQuery = ""
            renderVisibleItems()
            return true
        }
        if (currentVaultFolder.isNotEmpty()) {
            currentVaultFolder = currentVaultFolder.substringBeforeLast('/', "")
            renderVisibleItems()
            return true
        }
        return false
    }

    // =========================================================================
    // View Mode, Sort, Lock & Direct `+` Add Menu
    // =========================================================================

    fun currentViewMode(): ViewMode = viewMode

    fun currentSortState(): Pair<SortMode, Boolean> = sortMode to sortAscending

    fun applySortFromSheet(mode: SortMode, ascending: Boolean) {
        sortMode = mode
        sortAscending = ascending
        context?.getSharedPreferences(VAULT_UI_PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putString("vault_sort_mode", sortMode.name)
            ?.putBoolean("vault_sort_asc", sortAscending)
            ?.apply()
        renderVisibleItems()
    }

    fun openPlusSheet() {
        val act = activity as? MainActivity ?: return
        val entries = buildList {
            add(
                SheetMenu.Entry(
                    label = getString(R.string.vault_add_files),
                    icon = R.drawable.ic_add
                ) { openAddFiles() }
            )
            add(
                SheetMenu.Entry(
                    label = getString(R.string.action_new_folder),
                    icon = R.drawable.ic_folder_new
                ) { promptCreateVaultFolder(act) }
            )
            add(
                SheetMenu.Entry(
                    label = getString(R.string.vault_action_backup),
                    icon = R.drawable.ic_file_lock
                ) { VaultBackupUi.showExportDialog(act) }
            )
            add(
                SheetMenu.Entry(
                    label = getString(R.string.vault_action_restore_backup),
                    icon = R.drawable.ic_vault_restore
                ) {
                    act.pickFilesInternal(keepVaultSession = true) { paths ->
                        val picked = paths.firstOrNull()?.let { File(it) } ?: return@pickFilesInternal
                        if (isAdded) {
                            VaultBackupUi.showRestoreDialog(act, picked) { refresh() }
                        }
                    }
                }
            )
        }
        SheetMenu.show(act, getString(R.string.nav_vault), entries)
    }

    private fun promptCreateVaultFolder(act: MainActivity) {
        val parentFolder = currentVaultFolder
        val snapshot = allEntries
        MainDialogs.showNameDialog(
            act = act,
            title = act.getString(R.string.title_new_folder),
            hint = act.getString(R.string.hint_folder_name),
            iconRes = R.drawable.ic_folder_new,
            isNameTaken = { candidate ->
                val (folders, directFiles) =
                    VaultManager.listFolderContents(snapshot, parentFolder)
                folders.any { it.name.equals(candidate, ignoreCase = true) } ||
                    directFiles.any { it.originalName.equals(candidate, ignoreCase = true) }
            }
        ) { rawName ->
            val name = rawName.trim()
            if (name.isEmpty()) return@showNameDialog
            val appCtx = act.applicationContext
            AppExecutors.io {
                val created = VaultManager.createFolder(appCtx, parentFolder, name)
                val latest = VaultManager.listEntries(appCtx)
                act.runOnUiThread {
                    if (!isAdded || !viewReady) return@runOnUiThread
                    bindLoadedEntries(latest)
                    if (!created) {
                        Notify.show(act, getString(R.string.err_already_exists), error = true)
                    }
                }
            }
        }
    }

    fun openAddFiles() {
        val act = activity as? MainActivity ?: return
        if (!BiometricAuth.ensureDeviceSecured(act)) return
        act.pickFilesInternal(keepVaultSession = true) { paths ->
            if (isAdded) importPickedPathsToVault(paths)
        }
    }

    private fun importPickedPathsToVault(paths: List<String>) {
        val act = activity as? MainActivity ?: return
        val appCtx = act.applicationContext
        val destFolder = currentVaultFolder
        val items = paths.mapNotNull { p ->
            val f = File(p)
            if (f.exists() && f.canRead()) FileItem.fromFile(f) else null
        }
        if (items.isEmpty()) return
        if (items.size == 1 && items[0].extension.equals(VaultBackup.EXTENSION, ignoreCase = true)) {
            VaultBackupUi.showRestoreDialog(act, File(items[0].path)) { refresh() }
            return
        }
        val staged = VaultManager.stageInstantMoveToVault(appCtx, items)
        if (staged.isEmpty()) return
        Notify.show(act, getString(R.string.vault_moved_count, staged.size), iconRes = R.drawable.ic_shield)
        AppExecutors.io {
            val totalMoved = VaultManager.commitStagedMoveToVault(appCtx, staged, destFolder)
            val latest = VaultManager.listEntries(appCtx)
            act.runOnUiThread {
                if (!isAdded || act.isFinishing || act.isDestroyed) return@runOnUiThread
                BrowseFragment.invalidateDirSnapshots()
                act.refreshHomeIfCached()
                act.updateDrawerStorage()
                if (viewReady) bindLoadedEntries(latest)
                if (totalMoved == 0) {
                    Notify.show(act, getString(R.string.msg_could_not_import_that_file), error = true)
                }
            }
        }
    }

    fun openSortMenu() {
        val act = activity as? MainActivity ?: return
        ViewOptionsSheet.showSortMenuForVault(act, this)
    }

    fun applyViewSettings() {
        if (!viewReady) return
        val prevGrid = viewMode == ViewMode.GRID
        val prevCols = adapter.gridColumns
        syncAdapterPrefs()
        val nowGrid = viewMode == ViewMode.GRID
        if (prevGrid != nowGrid || (nowGrid && prevCols != adapter.gridColumns) || recycler.layoutManager == null) {
            applyLayoutManager()
        }
        adapter.notifyDataSetChanged()
        (activity as? MainActivity)?.syncBrowseChrome()
    }

    private fun syncAdapterPrefs() {
        val act = activity as? MainActivity ?: return
        val prefs = act.prefs
        viewMode = runCatching { ViewMode.valueOf(prefs.viewMode) }.getOrDefault(ViewMode.GRID)
        adapter.viewMode = viewMode
        adapter.gridColumns = prefs.gridColumns
        adapter.textScale = prefs.textScale
        adapter.itemScalePercent = prefs.itemScalePercent
        adapter.showExtensions = prefs.showExtensions
        adapter.showSizes = prefs.showSizes
    }

    private fun applyLayoutManager() {
        val ctx = context ?: return
        val act = activity as? MainActivity
        recycler.layoutManager = if (viewMode == ViewMode.GRID) {
            GridLayoutManager(ctx, (act?.prefs?.gridColumns ?: 3).coerceIn(2, 5))
        } else {
            LinearLayoutManager(ctx)
        }
    }

    // =========================================================================
    // Data Loading & Binding
    // =========================================================================

    override fun refresh() {
        if (!viewReady) return
        val warm = VaultManager.peekEntries()
        if (warm != null) {
            hasLoadedOnce = true
            bindLoadedEntries(warm)
            return
        }
        val ctx = context?.applicationContext ?: return
        val snap = ++loadGeneration
        AppExecutors.nav {
            val loaded = VaultManager.listEntries(ctx)
            activity?.runOnUiThread {
                if (!viewReady || snap != loadGeneration) return@runOnUiThread
                hasLoadedOnce = true
                bindLoadedEntries(loaded)
            }
        }
    }

    private fun bindLoadedEntries(loaded: List<VaultManager.Entry>) {
        allEntries = loaded
        entriesById = loaded.associateBy { it.id }
        renderVisibleItems()
    }

    private fun renderVisibleItems() {
        if (!viewReady) return
        val ctx = context ?: return
        syncAdapterPrefs()
        renderBreadcrumbs(ctx)

        val isSearching = searchQuery.isNotEmpty()
        val rawFiles: List<VaultManager.Entry>
        val rawFolders: List<VaultManager.VirtualFolder>

        if (isSearching) {
            val (subDirs, _) = VaultManager.listFolderContents(allEntries, currentVaultFolder)
            rawFolders = subDirs.filter { it.name.contains(searchQuery, ignoreCase = true) }
            rawFiles = allEntries.filter { e ->
                if (e.isFolderMarker) return@filter false
                val inScope = if (currentVaultFolder.isEmpty()) true else {
                    val ef = VaultManager.normalizeVaultFolder(e.vaultFolder)
                    ef == currentVaultFolder || ef.startsWith("$currentVaultFolder/")
                }
                inScope && (
                    e.originalName.contains(searchQuery, ignoreCase = true) ||
                        e.vaultFolder.contains(searchQuery, ignoreCase = true)
                    )
            }
        } else {
            val (folders, files) = VaultManager.listFolderContents(allEntries, currentVaultFolder)
            rawFolders = folders
            rawFiles = files
        }

        val folderComparator = Comparator<VaultManager.VirtualFolder> { a, b ->
            val cmp = when (sortMode) {
                SortMode.NAME -> a.name.lowercase(Locale.ROOT).compareTo(b.name.lowercase(Locale.ROOT))
                SortMode.SIZE -> a.totalBytes.compareTo(b.totalBytes)
                SortMode.DATE -> a.latestAddedAt.compareTo(b.latestAddedAt)
            }
            if (cmp != 0) (if (sortAscending) cmp else -cmp)
            else a.name.lowercase(Locale.ROOT).compareTo(b.name.lowercase(Locale.ROOT))
        }

        val fileComparator = Comparator<VaultManager.Entry> { a, b ->
            val cmp = when (sortMode) {
                SortMode.NAME -> a.originalName.lowercase(Locale.ROOT).compareTo(b.originalName.lowercase(Locale.ROOT))
                SortMode.SIZE -> a.size.compareTo(b.size)
                SortMode.DATE -> a.addedAt.compareTo(b.addedAt)
            }
            if (cmp != 0) (if (sortAscending) cmp else -cmp)
            else a.originalName.lowercase(Locale.ROOT).compareTo(b.originalName.lowercase(Locale.ROOT))
        }

        val sortedFolders = rawFolders.sortedWith(folderComparator)
        val sortedFiles = rawFiles.sortedWith(fileComparator)

        val nextItems = ArrayList<FileItem>(sortedFolders.size + sortedFiles.size)
        val folderSizes = HashMap<String, Long>(sortedFolders.size)
        val folderCounts = HashMap<String, Int>(sortedFolders.size)
        val folderLookup = HashMap<String, VaultManager.VirtualFolder>(sortedFolders.size)
        val trails = HashMap<String, String>(sortedFiles.size)
        val dateFmt = SimpleDateFormat("dd MMM yyyy", Locale.getDefault())

        for (f in sortedFolders) {
            val vPath = "${FileAdapter.VAULT_DIR_URI_PREFIX}${f.fullVaultPath}"
            folderLookup[vPath] = f
            folderSizes[vPath] = f.totalBytes
            folderCounts[vPath] = f.itemCount
            nextItems.add(
                FileItem(
                    path = vPath,
                    name = f.name,
                    isDirectory = true,
                    size = f.totalBytes,
                    lastModified = f.latestAddedAt,
                    extension = ""
                )
            )
        }

        for (e in sortedFiles) {
            val vPath = "${FileAdapter.VAULT_URI_PREFIX}${e.id}"
            val subFolderHint = if (isSearching && e.vaultFolder.isNotEmpty()) {
                " · ${e.vaultFolder}"
            } else ""
            if (viewMode != ViewMode.GRID) {
                trails[vPath] = "${dateFmt.format(Date(e.addedAt))}$subFolderHint"
            }
            nextItems.add(
                FileItem(
                    path = vPath,
                    name = e.originalName,
                    isDirectory = false,
                    size = e.size,
                    lastModified = e.addedAt,
                    extension = e.extension
                )
            )
        }

        foldersByVirtualPath = folderLookup
        visibleItems = nextItems
        adapter.folderSizes = folderSizes
        adapter.folderCounts = folderCounts
        adapter.trailHints = trails

        val validPaths = nextItems.mapTo(HashSet(nextItems.size)) { it.path }
        val prevSelCount = selectedPaths.size
        selectedPaths.retainAll(validPaths)
        if (selectedPaths.isEmpty()) lastRangeAnchorPath = null

        adapter.setSelected(selectedPaths.toSet())
        adapter.submit(nextItems)

        if (prevSelCount != selectedPaths.size) {
            (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.TAP)
        }

        if (!hasLoadedOnce) {
            emptyBox.visibility = View.GONE
        } else if (nextItems.isEmpty()) {
            emptyBox.visibility = View.VISIBLE
            when {
                isSearching -> {
                    emptyTitle.text = getString(R.string.search_no_results_title)
                    emptyBody.text = ""
                    emptyBody.visibility = View.GONE
                }
                currentVaultFolder.isNotEmpty() -> {
                    emptyTitle.text = getString(R.string.msg_empty_folder)
                    emptyBody.text = ""
                    emptyBody.visibility = View.GONE
                }
                else -> {
                    emptyTitle.text = getString(R.string.vault_empty_title)
                    emptyBody.text = getString(R.string.vault_empty_body)
                    emptyBody.visibility = View.VISIBLE
                }
            }
        } else {
            emptyBox.visibility = View.GONE
        }
    }

    private fun renderBreadcrumbs(ctx: Context) {
        if (currentVaultFolder.isEmpty()) {
            breadcrumbScroll.visibility = View.GONE
            breadcrumbRow.removeAllViews()
            return
        }
        breadcrumbScroll.visibility = View.VISIBLE
        breadcrumbRow.removeAllViews()
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d).roundToInt()
        val colorPrimary = ThemeHelper.resolveColor(ctx, "colorPrimary")
        val colorMuted = ThemeHelper.resolveColor(ctx, "colorOnSurfaceVariant")
        val colorChip = ThemeHelper.resolveColor(ctx, "colorSurfaceContainerHigh")

        fun addCrumb(label: String, targetFolder: String, active: Boolean) {
            breadcrumbRow.addView(TextView(ctx).apply {
                text = label
                textSize = 12f
                setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
                setTextColor(if (active) colorPrimary else colorMuted)
                if (active) setTypeface(typeface, Typeface.BOLD)
                background = GradientDrawable().apply {
                    cornerRadius = dp(99f).toFloat()
                    setColor(colorChip)
                }
                setOnClickListener {
                    if (currentVaultFolder != targetFolder) {
                        currentVaultFolder = targetFolder
                        (activity as? MainActivity)?.endSelection() ?: clearSelection()
                        renderVisibleItems()
                    }
                }
            })
        }

        addCrumb(getString(R.string.nav_vault), "", false)
        val parts = currentVaultFolder.split('/').filter { it.isNotEmpty() }
        var acc = ""
        parts.forEachIndexed { idx, part ->
            breadcrumbRow.addView(TextView(ctx).apply {
                text = " › "
                textSize = 12.5f
                setTextColor(colorMuted)
            })
            acc = if (acc.isEmpty()) part else "$acc/$part"
            addCrumb(part, acc, idx == parts.lastIndex)
        }
    }

    // =========================================================================
    // ListHost Selection & Batch Operations
    // =========================================================================

    private fun onItemClicked(item: FileItem) {
        if (selectedPaths.isNotEmpty()) {
            toggleSelection(item)
            return
        }
        if (item.isDirectory && item.path.startsWith(FileAdapter.VAULT_DIR_URI_PREFIX)) {
            currentVaultFolder = item.path.removePrefix(FileAdapter.VAULT_DIR_URI_PREFIX)
            renderVisibleItems()
            scrollToTop()
            return
        }
        val id = item.path.removePrefix(FileAdapter.VAULT_URI_PREFIX)
        entriesById[id]?.let { openVaultEntry(it) }
    }

    private fun onItemLongClicked(item: FileItem) {
        val anchorPath = lastRangeAnchorPath
        if (selectedPaths.isNotEmpty() && anchorPath != null && anchorPath != item.path) {
            val list = adapter.items
            val idxA = list.indexOfFirst { it.path == anchorPath }
            val idxB = list.indexOfFirst { it.path == item.path }
            if (idxA >= 0 && idxB >= 0) {
                for (i in min(idxA, idxB)..max(idxA, idxB)) selectedPaths.add(list[i].path)
                lastRangeAnchorPath = item.path
                syncAdapterSelection()
                (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.TAP)
                return
            }
        }
        toggleSelection(item)
    }

    private fun toggleSelection(item: FileItem) {
        if (!selectedPaths.add(item.path)) {
            selectedPaths.remove(item.path)
        } else {
            lastRangeAnchorPath = item.path
        }
        syncAdapterSelection()
        val act = activity as? MainActivity
        if (selectedPaths.isEmpty()) {
            lastRangeAnchorPath = null
            act?.updateSelection(emptyList(), MainActivity.SelectionOrigin.TAP)
        } else {
            act?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.TAP)
        }
    }

    private fun syncAdapterSelection() {
        if (viewReady) adapter.setSelected(selectedPaths.toSet())
    }

    override fun clearSelection() {
        if (selectedPaths.isEmpty() && !adapter.selectionMode) return
        selectedPaths.clear()
        lastRangeAnchorPath = null
        syncAdapterSelection()
    }

    override fun selectedItems(): List<FileItem> =
        visibleItems.filter { selectedPaths.contains(it.path) }

    override fun selectAll() {
        if (visibleItems.isEmpty()) return
        selectedPaths = visibleItems.mapTo(LinkedHashSet(visibleItems.size)) { it.path }
        lastRangeAnchorPath = visibleItems.lastOrNull()?.path
        syncAdapterSelection()
        (activity as? MainActivity)?.updateSelection(selectedItems(), MainActivity.SelectionOrigin.ALL)
    }

    override fun selectSimilar(): Int = 0

    override fun scrollToTop() {
        if (viewReady) recycler.scrollToPosition(0)
    }

    private fun selectedParts(): Pair<Set<String>, Set<String>> {
        val fileIds = LinkedHashSet<String>()
        val folderPaths = LinkedHashSet<String>()
        for (p in selectedPaths) {
            when {
                p.startsWith(FileAdapter.VAULT_URI_PREFIX) ->
                    fileIds.add(p.removePrefix(FileAdapter.VAULT_URI_PREFIX))
                p.startsWith(FileAdapter.VAULT_DIR_URI_PREFIX) ->
                    folderPaths.add(p.removePrefix(FileAdapter.VAULT_DIR_URI_PREFIX))
            }
        }
        return fileIds to folderPaths
    }

    fun restoreSelected() {
        val act = activity as? MainActivity ?: return
        val (fileIds, folderPaths) = selectedParts()
        if (fileIds.isEmpty() && folderPaths.isEmpty()) return
        val appCtx = act.applicationContext

        act.endSelection()
        val (preDetached, kept) = VaultManager.detachEntriesOptimistic(fileIds, folderPaths)
        if (kept.isNotEmpty() || preDetached.isNotEmpty()) bindLoadedEntries(kept)
        val optimisticCount = preDetached.count { !it.isFolderMarker }.coerceAtLeast(fileIds.size)
        if (optimisticCount > 0) {
            Notify.show(act, getString(R.string.vault_restored_batch_msg, optimisticCount), iconRes = R.drawable.ic_vault_restore)
        }

        AppExecutors.io {
            VaultManager.restoreBatch(appCtx, preDetached, fileIds, folderPaths)
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                BrowseFragment.invalidateDirSnapshots()
                act.refreshHomeIfCached()
                if (viewReady) {
                    val latest = VaultManager.peekEntries()
                    if (latest != null && latest.size != allEntries.size) bindLoadedEntries(latest)
                }
            }
        }
    }

    fun deleteSelected() {
        val act = activity as? MainActivity ?: return
        val (fileIds, folderPaths) = selectedParts()
        val count = selectedPaths.size
        if (count == 0) return
        DialogCard.confirm(
            context = act,
            title = resources.getQuantityString(R.plurals.msg_selected_items, count, count),
            body = getString(R.string.vault_delete_permanent_body),
            action = getString(R.string.action_delete_forever),
            danger = true
        ) {
            val appCtx = act.applicationContext
            act.endSelection()
            val (preDetached, kept) = VaultManager.detachEntriesOptimistic(fileIds, folderPaths)
            if (kept.isNotEmpty() || preDetached.isNotEmpty()) bindLoadedEntries(kept)
            AppExecutors.io {
                VaultManager.deleteBatch(appCtx, preDetached, fileIds, folderPaths)
                act.runOnUiThread {
                    if (!act.isFinishing && !act.isDestroyed && viewReady) {
                        val latest = VaultManager.peekEntries()
                        if (latest != null && latest.size != allEntries.size) bindLoadedEntries(latest)
                    }
                }
            }
        }
    }

    fun showSelectedProperties() {
        val act = activity as? MainActivity ?: return
        val sel = selectedItems()
        if (sel.isEmpty()) return
        val dateFmt = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
        if (sel.size == 1) {
            val single = sel[0]
            if (single.isDirectory && single.path.startsWith(FileAdapter.VAULT_DIR_URI_PREFIX)) {
                val vf = foldersByVirtualPath[single.path]
                val body = buildString {
                    appendLine("Name:           ${single.name}")
                    appendLine("SupaVault path: /${vf?.fullVaultPath ?: single.name}")
                    appendLine("Items:          ${vf?.itemCount ?: 0}")
                    append("Total size:     ${FileUtils.formatSize(vf?.totalBytes ?: 0L)}")
                }
                DialogCard.panel(act, single.name, body)
            } else {
                val id = single.path.removePrefix(FileAdapter.VAULT_URI_PREFIX)
                val e = entriesById[id] ?: return
                val vaultLoc = if (e.vaultFolder.isEmpty()) "/" else "/${e.vaultFolder}"
                val body = buildString {
                    appendLine("Name:           ${e.originalName}")
                    appendLine("Size:           ${FileUtils.formatSize(e.size)} (${e.size} B)")
                    appendLine("SupaVault path: $vaultLoc")
                    appendLine("Origin dir:     ${e.originalParent}")
                    appendLine("Added:          ${dateFmt.format(Date(e.addedAt))}")
                    append("Modified:       ${dateFmt.format(Date(e.lastModified))}")
                }
                DialogCard.panel(act, e.originalName, body)
            }
        } else {
            val totalBytes = sel.sumOf { item ->
                if (item.isDirectory) adapter.folderSizes[item.path] ?: 0L else item.size
            }
            val dirs = sel.count { it.isDirectory }
            val files = sel.size - dirs
            val body = buildString {
                appendLine("Selected:    ${sel.size} (${files} file(s), ${dirs} folder(s))")
                append("Total size:  ${FileUtils.formatSize(totalBytes)}")
            }
            DialogCard.panel(
                act,
                resources.getQuantityString(R.plurals.msg_selected_items, sel.size, sel.size),
                body
            )
        }
    }

    private fun openVaultEntry(entry: VaultManager.Entry) {
        val act = activity as? MainActivity ?: return
        val cat = entry.category()
        if (cat == Category.VIDEOS || cat == Category.AUDIO) {
            MediaActivity.openFromVault(act, entry)
            return
        }
        val appCtx = act.applicationContext
        AppExecutors.io {
            val temp = VaultManager.decryptForSessionOpen(appCtx, entry)
            act.runOnUiThread {
                if (!isAdded || act.isFinishing || act.isDestroyed) return@runOnUiThread
                if (temp == null) {
                    Notify.show(act, getString(R.string.msg_file_not_found), error = true)
                    return@runOnUiThread
                }
                if (!QuickView.openVaultTempFile(act, temp, entry.originalName, entry.extension)) {
                    Notify.show(act, getString(R.string.msg_no_app_can_open_this_file), error = true)
                }
            }
        }
    }

    companion object {
        private const val VAULT_UI_PREFS = "supafile_vault_ui"
    }
}

