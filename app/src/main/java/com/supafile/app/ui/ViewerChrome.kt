package com.supafile.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.ClipData
import android.content.ComponentName
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.DocumentTools
import com.supafile.app.engine.DropBasket
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.ReadingHub
import com.supafile.app.engine.Repo
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.SortMode
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.BiometricAuth
import com.supafile.app.util.ExternalOpen
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File
import kotlin.math.roundToInt

/**
 * The one viewer bar + shared document search bar, page-indicator pill,
 * folder-sibling sort helper, and unified viewer 3-dot overflow sheet.
 *
 * Every full-screen surface — image viewer, PDF viewer, text/Office reader, media
 * player — gets the same chrome bar and the same Material 3 overflow menu.
 */
class ViewerChrome private constructor(
    private val activity: Activity,
    private val bar: View,
    private val actions: LinearLayout
) {

    class SearchController internal constructor(
        private val activity: Activity,
        private val normalRow: View,
        private val searchRow: LinearLayout,
        val input: EditText,
        private val counterView: TextView,
        private val btnPrev: MaterialButton,
        private val btnNext: MaterialButton,
        private val onClosed: () -> Unit,
        private val onOpenedWithExistingQuery: (String) -> Unit,
        private val onEnsureChromeVisible: () -> Unit = {}
    ) {
        var isOpen: Boolean = false
            private set

        val query: String
            get() = input.text?.toString().orEmpty()

        fun setOpen(open: Boolean) {
            isOpen = open
            if (open) onEnsureChromeVisible()
            normalRow.visibility = if (open) View.GONE else View.VISIBLE
            searchRow.visibility = if (open) View.VISIBLE else View.GONE
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            if (open) {
                input.requestFocus()
                input.post { imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
                val existing = query
                if (existing.isNotEmpty()) onOpenedWithExistingQuery(existing)
            } else {
                input.setText("")
                imm?.hideSoftInputFromWindow(input.windowToken, 0)
                setCounter(visible = false, label = "", navEnabled = false)
                onClosed()
            }
        }

        fun setCounter(visible: Boolean, label: String, navEnabled: Boolean) {
            counterView.visibility = if (visible) View.VISIBLE else View.GONE
            counterView.text = label
            val alpha = if (navEnabled) 1f else 0.38f
            btnPrev.alpha = alpha
            btnNext.alpha = alpha
        }
    }

    val view: View get() = bar

    val title: TextView get() = bar.findViewById(R.id.text_chrome_title)

    var isScrollHidden: Boolean = false
        private set

    var pinVisibleWhen: () -> Boolean = { false }
    var onScrollHiddenChanged: (Boolean) -> Unit = {}

    private var scrollAccumPx: Int = 0
    private var statusScrimView: View? = null

    private val inflater: LayoutInflater get() = LayoutInflater.from(activity)

    /**
     * Attaches a darkened status-bar scrim for white-paper document viewers so
     * system status-bar indicators remain clearly legible at a glance while scrolling.
     */
    fun attachDocumentStatusScrim(root: ViewGroup) {
        if (statusScrimView != null) return
        val density = activity.resources.displayMetrics.density
        val scrim = View(activity).apply {
            isClickable = false
            isFocusable = false
            alpha = 0f
            visibility = View.GONE
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xB8000000.toInt(), 0x8F000000.toInt(), Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (34 * density).roundToInt(),
                Gravity.TOP
            )
        }
        val barIdx = root.indexOfChild(bar)
        if (barIdx >= 0) root.addView(scrim, barIdx) else root.addView(scrim)
        ViewCompat.setOnApplyWindowInsetsListener(scrim) { v, insets ->
            val top = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            ).top
            val wanted = (top + (6 * density).roundToInt()).coerceAtLeast((28 * density).roundToInt())
            v.layoutParams?.let { lp ->
                if (lp.height != wanted) {
                    lp.height = wanted
                    v.layoutParams = lp
                }
            }
            insets
        }
        statusScrimView = scrim
    }

    private fun syncDocumentStatusScrim(hidden: Boolean, animate: Boolean) {
        val scrim = statusScrimView ?: return
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        scrim.animate().cancel()
        if (hidden) {
            controller.isAppearanceLightStatusBars = false
            scrim.visibility = View.VISIBLE
            if (animate) {
                scrim.animate().alpha(1f).setDuration(180L).start()
            } else {
                scrim.alpha = 1f
            }
        } else {
            val night = ThemeHelper.isNight(activity, AppPrefs(activity))
            controller.isAppearanceLightStatusBars = !night
            if (animate) {
                scrim.animate()
                    .alpha(0f)
                    .setDuration(180L)
                    .withEndAction {
                        if (!isScrollHidden) scrim.visibility = View.GONE
                    }
                    .start()
            } else {
                scrim.alpha = 0f
                scrim.visibility = View.GONE
            }
        }
    }

    fun setScrollHidden(hidden: Boolean, animate: Boolean = true) {
        val targetHidden = if (hidden && pinVisibleWhen()) false else hidden
        if (isScrollHidden == targetHidden && animate) return
        isScrollHidden = targetHidden
        scrollAccumPx = 0
        bar.animate().cancel()
        syncDocumentStatusScrim(targetHidden, animate)
        val density = activity.resources.displayMetrics.density
        val slidePx = (bar.height.takeIf { it > 0 } ?: (84 * density).roundToInt()).toFloat() + 12f * density
        if (targetHidden) {
            if (animate) {
                bar.animate()
                    .translationY(-slidePx)
                    .alpha(0f)
                    .setDuration(180L)
                    .withEndAction {
                        if (isScrollHidden) bar.visibility = View.INVISIBLE
                    }
                    .start()
            } else {
                bar.translationY = -slidePx
                bar.alpha = 0f
                bar.visibility = View.INVISIBLE
            }
        } else {
            bar.visibility = View.VISIBLE
            if (animate) {
                bar.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(190L)
                    .start()
            } else {
                bar.translationY = 0f
                bar.alpha = 1f
            }
        }
        onScrollHiddenChanged(targetHidden)
    }

    fun onContentScrolled(deltaPx: Int, atStart: Boolean = false) {
        if (pinVisibleWhen()) {
            if (isScrollHidden) setScrollHidden(hidden = false, animate = true)
            return
        }
        if (atStart) {
            scrollAccumPx = 0
            if (isScrollHidden) setScrollHidden(hidden = false, animate = true)
            return
        }
        if ((deltaPx > 0 && scrollAccumPx < 0) || (deltaPx < 0 && scrollAccumPx > 0)) {
            scrollAccumPx = 0
        }
        scrollAccumPx += deltaPx
        val density = activity.resources.displayMetrics.density
        val hideThreshold = (18f * density).roundToInt()
        val showThreshold = -(14f * density).roundToInt()
        if (!isScrollHidden && scrollAccumPx > hideThreshold) {
            setScrollHidden(hidden = true, animate = true)
        } else if (isScrollHidden && scrollAccumPx < showThreshold) {
            setScrollHidden(hidden = false, animate = true)
        }
    }

    fun action(
        icon: Int,
        description: String,
        danger: Boolean = false,
        onClick: () -> Unit
    ): MaterialButton {
        val chip = inflater.inflate(
            if (danger) R.layout.item_chrome_chip_danger else R.layout.item_chrome_chip,
            actions,
            false
        ) as MaterialButton
        chip.setIconResource(icon)
        chip.contentDescription = description
        chip.setOnClickListener { onClick() }
        actions.addView(chip)
        return chip
    }

    /** Adds a share action for the currently visible item; vault content stays private. */
    fun shareAction(vaultMode: Boolean, currentItem: () -> FileItem?): MaterialButton? {
        fun isTrashed(item: FileItem): Boolean {
            val file = File(item.path)
            return FileOps.isNativeTrashName(file.name) ||
                file.parentFile?.let { FileOps.isTrashDirName(it.name) } == true
        }
        if (vaultMode || currentItem()?.let(::isTrashed) == true) return null
        return action(R.drawable.ic_share, activity.getString(R.string.action_share)) {
            val item = currentItem() ?: return@action
            if (isTrashed(item)) return@action
            if (!shareViewerItem(activity, item)) {
                Notify.show(activity, activity.getString(R.string.viewer_share_failed), error = true)
            }
        }
    }

    fun onBack(onBack: (() -> Unit)? = null) {
        bar.findViewById<View>(R.id.btn_chrome_back).setOnClickListener {
            if (onBack != null) onBack() else ExternalOpen.closeViewer(activity)
        }
    }

    /**
     * Attaches an inline Find-in-document row (`Back`, `EditText`, match counter,
     * `Prev`, `Next`) inside the viewer chrome bar.
     */
    fun attachSearchBar(
        hint: String,
        closeDesc: String = activity.getString(R.string.action_close),
        prevDesc: String = "Previous match",
        nextDesc: String = "Next match",
        onQueryChanged: (String) -> Unit,
        onSubmit: (String) -> Unit,
        onStep: (Int) -> Unit,
        onClosed: () -> Unit = {},
        onOpenedWithExistingQuery: (String) -> Unit = {}
    ): SearchController {
        val host = bar as FrameLayout
        val normalRow = host.getChildAt(0)
        val density = activity.resources.displayMetrics.density
        val onSurface = ThemeHelper.resolveColor(activity, "colorOnSurface", Color.WHITE)
        val hintColor = (onSurface and 0x00FFFFFF) or 0x80000000.toInt()

        fun makeChip(iconRes: Int, desc: String, leading: Boolean, onTap: () -> Unit): MaterialButton {
            val chip = inflater.inflate(R.layout.item_chrome_chip, host, false) as MaterialButton
            chip.setIconResource(iconRes)
            chip.contentDescription = desc
            chip.layoutParams = LinearLayout.LayoutParams(
                (44 * density).roundToInt(),
                (44 * density).roundToInt()
            ).apply {
                if (!leading) marginStart = (6 * density).roundToInt()
            }
            chip.setOnClickListener { if (chip.alpha > 0.5f) onTap() }
            return chip
        }

        val searchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding((12 * density).roundToInt(), 0, (16 * density).roundToInt(), 0)
        }

        lateinit var controller: SearchController
        val btnBack = makeChip(R.drawable.ic_back, closeDesc, leading = true) {
            controller.setOpen(false)
        }
        val editInput = EditText(activity).apply {
            background = null
            this.hint = hint
            setHintTextColor(hintColor)
            setTextColor(onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            val hPad = (10 * density).roundToInt()
            setPadding(hPad, 0, hPad, 0)
            setOnEditorActionListener { v, actionId, event ->
                val isEnter = event != null && event.action == KeyEvent.ACTION_DOWN &&
                    (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                    onSubmit(text?.toString().orEmpty())
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(v.windowToken, 0)
                    v.clearFocus()
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (controller.isOpen) onQueryChanged(s?.toString().orEmpty())
                }
            })
        }
        val counterView = TextView(activity).apply {
            setTextColor((onSurface and 0x00FFFFFF) or 0xB3000000.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, (4 * density).roundToInt(), 0)
            visibility = View.GONE
        }
        val btnPrev = makeChip(R.drawable.ic_up, prevDesc, leading = false) { onStep(-1) }
        val btnNext = makeChip(R.drawable.ic_down, nextDesc, leading = false) { onStep(1) }

        searchRow.addView(btnBack)
        searchRow.addView(editInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(counterView)
        searchRow.addView(btnPrev)
        searchRow.addView(btnNext)
        host.addView(
            searchRow,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        controller = SearchController(
            activity = activity,
            normalRow = normalRow,
            searchRow = searchRow,
            input = editInput,
            counterView = counterView,
            btnPrev = btnPrev,
            btnNext = btnNext,
            onClosed = onClosed,
            onOpenedWithExistingQuery = onOpenedWithExistingQuery,
            onEnsureChromeVisible = { setScrollHidden(hidden = false, animate = true) }
        )
        controller.setCounter(visible = false, label = "", navEnabled = false)
        return controller
    }

    companion object {

        /** Share regular files, plus only the explicitly staged viewer-cache folders. */
        private fun shareViewerItem(activity: Activity, item: FileItem): Boolean = runCatching {
            val file = File(item.path).canonicalFile
            val cacheRoot = activity.cacheDir.canonicalFile
            val allowedRoots = listOf(File(cacheRoot, "external_open"), File(cacheRoot, "archive_preview"))
            val isStagedViewerFile = allowedRoots.any { root ->
                val prefix = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
                file.path.startsWith(prefix)
            }
            if (!isStagedViewerFile) return@runCatching FileOps.share(activity, listOf(item))
            if (!file.isFile || !file.canRead()) return@runCatching false
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", file)
            val ext = item.extension.ifEmpty { FileItem.extensionOf(item.name) }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = FileUtils.mimeTypeOf(ext)
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, activity.getString(R.string.action_share)).apply {
                putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                    arrayOf(ComponentName(activity, ExternalOpenActivity::class.java)))
            }
            activity.startActivity(chooser)
            true
        }.getOrDefault(false)

        fun attach(activity: Activity, root: ViewGroup, name: String): ViewerChrome {
            val existing = root.findViewById<View>(R.id.viewer_bar)
            val bar = existing ?: LayoutInflater.from(activity)
                .inflate(R.layout.include_viewer_bar, root, false)
            if (existing == null) {
                if (root is FrameLayout) root.addView(bar)
                else root.addView(bar, 0)
            }
            val actions = bar.findViewById<LinearLayout>(R.id.chrome_actions)
            val chrome = ViewerChrome(activity, bar, actions)
            chrome.title.text = name
            chrome.onBack()

            val card = bar as MaterialCardView
            val rowHeight = (64 * activity.resources.displayMetrics.density).toInt()
            ViewCompat.setOnApplyWindowInsetsListener(card) { v, insets ->
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                val top = bars.top
                card.setContentPadding(bars.left, top, bars.right, 0)
                (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    lp.height = rowHeight + top
                    lp.topMargin = 0
                    v.layoutParams = lp
                }
                insets
            }
            return chrome
        }

        /** Lists sibling files of [category] in [targetFile]'s folder using its active sort order. */
        fun listFolderSiblings(
            targetFile: File,
            prefs: AppPrefs,
            category: Category
        ): List<FileItem> {
            if (FileOps.isNativeTrashName(targetFile.name) || FileOps.peekCachedTrash()?.any {
                    targetFile.absolutePath == File(it.item.path).absolutePath ||
                        targetFile.absolutePath.startsWith(File(it.item.path).absolutePath.trimEnd('/') + "/")
                } == true) return listOf(FileItem.fromFile(targetFile))
            val folder = targetFile.parentFile ?: return if (targetFile.isFile) {
                listOf(FileItem.fromFile(targetFile))
            } else {
                emptyList()
            }
            val includeHidden = prefs.showHidden || targetFile.name.startsWith(".")
            val filtered = FileUtils.listChildren(folder, showHidden = includeHidden)
                .filter { !it.isDirectory && FileUtils.categoryOf(it) == category }
            val (modeName, asc) = if (
                !prefs.hasExplicitSortFor(folder) &&
                (category == Category.IMAGES || category == Category.VIDEOS)
            ) {
                prefs.sortForCategory(category.name)
            } else {
                prefs.sortFor(folder)
            }
            val mode = runCatching { SortMode.valueOf(modeName) }.getOrDefault(SortMode.NAME)
            val sorted = FileUtils.sortItems(filtered, mode, asc)
            return if (sorted.any { it.path == targetFile.absolutePath } || !targetFile.isFile) {
                sorted
            } else {
                sorted + FileItem.fromFile(targetFile)
            }
        }

        /** Shared floating `page / total` pill attached to the bottom-end of [host]. */
        fun attachPagePill(host: FrameLayout, onTap: () -> Unit): TextView {
            val ctx = host.context
            val density = ctx.resources.displayMetrics.density
            val pill = TextView(ctx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 99f * density
                    setColor(0xDB1E293B.toInt())
                }
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                val hPad = (14 * density).roundToInt()
                val vPad = (5 * density).roundToInt()
                setPadding(hPad, vPad, hPad, vPad)
                elevation = 3f * density
                visibility = View.GONE
                isClickable = true
                isFocusable = true
                setOnClickListener { onTap() }
            }
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                marginEnd = (16 * density).roundToInt()
                bottomMargin = (20 * density).roundToInt()
            }
            host.addView(pill, lp)
            return pill
        }

        /** Shared `Go to page (1–N)` DialogCard for PDF & slide/chapter viewers. */
        fun showJumpToPageDialog(context: Context, totalPages: Int, onPageChosen: (Int) -> Unit) {
            if (totalPages <= 1) return
            DialogCard.input(
                context = context,
                title = "Go to page (1–$totalPages)",
                hint = "1 – $totalPages",
                numeric = true
            ) { raw ->
                val num = raw.trim().toIntOrNull()
                if (num != null && num in 1..totalPages) {
                    onPageChosen(num - 1)
                }
            }
        }

        /** Shared 3-dot bottom-sheet menu across Image, PDF, Text/Office, and Media viewers. */
        fun showDocumentMoreMenu(
            activity: Activity,
            item: FileItem,
            vaultMode: Boolean,
            extraTopEntries: List<SheetMenu.Entry> = emptyList(),
            onBeforeTrash: (() -> Unit)? = null,
            onTrashFailed: (() -> Unit)? = null,
            onDeleted: (() -> Unit)? = null
        ) {
            val appCtx = activity.applicationContext
            val diskFile = File(item.path)
            val inTempCache = diskFile.absolutePath.startsWith(activity.cacheDir.absolutePath)

            // Native Trash entries must never receive the ordinary file action menu.
            if (!vaultMode && FileOps.isNativeTrashName(diskFile.name)) {
                fun runTrashAction(restore: Boolean) {
                    onBeforeTrash?.invoke()
                    AppExecutors.io {
                        val success = if (restore) FileOps.restoreTo(appCtx, item, null) != null
                        else FileOps.deleteForever(appCtx, item)
                        if (success) {
                            Repo.invalidateMemoryCaches()
                            BrowseFragment.invalidateDirSnapshots()
                            diskFile.parentFile?.let { Repo.indexDirectory(appCtx, it) }
                        }
                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            if (success) activity.finish() else {
                                onTrashFailed?.invoke()
                                Notify.show(activity, "Could not complete the Trash action", error = true)
                            }
                        }
                    }
                }
                val trashEntries = listOf(
                    SheetMenu.Entry(activity.getString(R.string.action_restore), R.drawable.ic_replay) {
                        runTrashAction(true)
                    },
                    SheetMenu.Entry(activity.getString(R.string.action_delete_forever), R.drawable.ic_trash) {
                        DialogCard.confirm(
                            context = activity,
                            title = activity.getString(R.string.confirm_erase_title, item.name),
                            body = activity.getString(R.string.confirm_erase_body, FileUtils.formatSize(item.size)),
                            action = activity.getString(R.string.action_erase),
                            danger = true
                        ) { runTrashAction(false) }
                    },
                    SheetMenu.Entry(activity.getString(R.string.action_properties), R.drawable.ic_info) {
                        MainDialogs.showPropertiesDialog(activity, listOf(item))
                    }
                )
                SheetMenu.show(activity, item.name, trashEntries)
                return
            }

            val entries = ArrayList<SheetMenu.Entry>(10)

            entries.addAll(extraTopEntries)
            if (!vaultMode) {
                if (ExternalOpen.isExternalCacheFile(activity, diskFile)) {
                    entries.add(
                        SheetMenu.Entry(
                            activity.getString(R.string.action_save_to_downloads),
                            R.drawable.ic_download
                        ) {
                            ExternalOpen.saveToDownloads(activity, diskFile)
                        }
                    )
                }
                if (DocumentTools.isPdfConvertibleImage(item)) {
                    entries.add(
                        SheetMenu.Entry(
                            activity.getString(R.string.action_save_as_pdf),
                            R.drawable.ic_file_pdf
                        ) {
                            DocumentToolsUi.showImagesToPdfDialog(activity, listOf(item))
                        }
                    )
                }
                if (DocumentTools.isJpegConvertible(item)) {
                    entries.add(
                        SheetMenu.Entry(
                            activity.getString(R.string.action_save_as_jpg),
                            R.drawable.ic_image
                        ) {
                            DocumentToolsUi.convertImagesToJpg(activity, listOf(item))
                        }
                    )
                }
                if (!inTempCache) {
                    entries.add(
                        SheetMenu.Entry(
                            activity.getString(R.string.action_create_archive),
                            R.drawable.ic_file_zip
                        ) {
                            DocumentToolsUi.showCreateArchiveDialog(activity, listOf(item))
                        }
                    )
                }
                if (!inTempCache) {
                    val starred = ReadingHub.isStarred(appCtx, item.path)
                    entries.add(
                        SheetMenu.Entry(
                            activity.getString(
                                if (starred) R.string.action_unstar else R.string.action_star
                            ),
                            if (starred) R.drawable.ic_star else R.drawable.ic_star_outline
                        ) {
                            val nowStarred = ReadingHub.toggleStar(appCtx, item.path)
                            Notify.show(
                                activity,
                                activity.getString(
                                    if (nowStarred) R.string.msg_starred else R.string.msg_unstarred
                                ),
                                iconRes = if (nowStarred) R.drawable.ic_star else R.drawable.ic_star_outline
                            )
                        }
                    )
                }
                entries.add(
                    SheetMenu.Entry(
                        activity.getString(R.string.action_add_to_basket),
                        R.drawable.ic_basket
                    ) {
                        val added = DropBasket.add(appCtx, listOf(item))
                        Notify.show(
                            activity,
                            if (added > 0) activity.getString(R.string.msg_added_to_basket, added)
                            else activity.getString(R.string.msg_already_in_basket),
                            iconRes = R.drawable.ic_basket
                        )
                    }
                )
                entries.add(
                    SheetMenu.Entry(
                        activity.getString(R.string.action_lock_in_vault),
                        R.drawable.ic_shield
                    ) {
                        if (!BiometricAuth.ensureDeviceSecured(activity)) return@Entry
                        onBeforeTrash?.invoke()
                        val staged = VaultManager.stageInstantMoveToVault(appCtx, listOf(item))
                        if (staged.isEmpty()) {
                            onTrashFailed?.invoke()
                            return@Entry
                        }
                        BrowseFragment.invalidateDirSnapshots()
                        Notify.show(
                            context = activity,
                            message = activity.getString(R.string.vault_moved_count, staged.size),
                            topCentered = true,
                            iconRes = R.drawable.ic_shield
                        )
                        AppExecutors.io {
                            VaultManager.commitStagedMoveToVault(appCtx, staged)
                        }
                        if (onDeleted != null) {
                            onDeleted()
                        } else {
                            activity.finish()
                        }
                    }
                )
                entries.add(
                    SheetMenu.Entry(
                        activity.getString(R.string.action_supabeam),
                        R.drawable.ic_supabeam
                    ) {
                        WifiTransferSheet.launchFromViewer(activity, item)
                    }
                )
                entries.add(
                    SheetMenu.Entry(
                        activity.getString(R.string.action_open_with),
                        R.drawable.ic_open
                    ) {
                        if (!FileOps.open(activity, item)) {
                            Notify.show(
                                activity,
                                activity.getString(R.string.msg_no_app_can_open_this_file),
                                error = true
                            )
                        }
                    }
                )
            }
            entries.add(
                SheetMenu.Entry(
                    activity.getString(R.string.action_properties),
                    R.drawable.ic_info
                ) {
                    if (vaultMode) {
                        val typeLabel = item.extension.uppercase().ifEmpty {
                            activity.getString(R.string.label_type_file)
                        }
                        DialogCard.notice(
                            context = activity,
                            title = item.name,
                            body = activity.getString(
                                R.string.msg_file_facts,
                                typeLabel,
                                FileUtils.formatSize(item.size),
                                activity.getString(R.string.nav_vault)
                            )
                        )
                    } else {
                        MainDialogs.showPropertiesDialog(activity, listOf(item))
                    }
                }
            )
            if (!vaultMode && !inTempCache) {
                entries.add(
                    SheetMenu.Entry(
                        activity.getString(R.string.action_delete),
                        R.drawable.ic_trash
                    ) {
                        DialogCard.confirm(
                            context = activity,
                            title = activity.getString(R.string.viewer_delete_sure, item.name),
                            body = activity.getString(R.string.msg_delete_moves_to_trash),
                            action = activity.getString(R.string.action_move_to_trash),
                            danger = true
                        ) {
                            onBeforeTrash?.invoke()
                            val appCtx = activity.applicationContext
                            val parentDir = diskFile.parentFile
                            AppExecutors.io {
                                val moved = FileOps.moveToTrash(appCtx, item) != null
                                if (moved) {
                                    Repo.invalidateMemoryCaches()
                                    BrowseFragment.invalidateDirSnapshots()
                                }
                                activity.runOnUiThread {
                                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                    if (moved) {
                                        if (onDeleted != null) {
                                            onDeleted()
                                        } else {
                                            activity.finish()
                                        }
                                    } else {
                                        onTrashFailed?.invoke()
                                        Notify.show(
                                            activity,
                                            activity.getString(R.string.msg_trash_failed),
                                            error = true
                                        )
                                    }
                                }
                                if (moved) {
                                    Repo.forget(appCtx, item.path)
                                    parentDir?.let { Repo.indexDirectory(appCtx, it) }
                                }
                            }
                        }
                    }
                )
            }

            if (entries.isNotEmpty()) {
                SheetMenu.show(activity, item.name, entries)
            }
        }
    }
}

