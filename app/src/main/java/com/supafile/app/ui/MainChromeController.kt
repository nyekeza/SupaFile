package com.supafile.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.os.Handler
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.navigation.NavigationView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.DropBasket
import com.supafile.app.engine.FileOps
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.ui.MainNavigationController.Screen
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import java.io.File

/**
 * Owns top-bar, floating bottom-bar, navigation drawer, inline search, FAB stack,
 * lazy `SelectionChrome` inflation, and the top-centered `chip_notice` host for [MainActivity].
 */
internal class MainChromeController(
    private val activity: MainActivity,
    private val mainHandler: Handler
) {
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var drawerHost: FrameLayout
    private lateinit var mainRoot: View
    private lateinit var topBar: View
    private lateinit var fragmentContainer: FrameLayout
    private var navigationView: NavigationView? = null

    private lateinit var btnDrawer: MaterialButton
    private lateinit var topSearchRow: View
    private lateinit var btnTopSearchBack: MaterialButton
    private lateinit var editTopSearch: EditText
    private lateinit var btnTopSearchClear: MaterialButton
    private lateinit var topTitleSlot: View
    private lateinit var btnTopSearch: MaterialButton
    private lateinit var btnTopSort: MaterialButton
    var isTopSearchOpen: Boolean = false
        private set

    private lateinit var analyzerTopActions: View
    private lateinit var btnAnalyzerSelect: MaterialButton
    private lateinit var btnAnalyzerRefresh: MaterialButton
    private lateinit var trashTopActions: View
    private lateinit var btnTrashTopRestoreAll: MaterialButton
    private lateinit var btnTrashTopEmpty: MaterialButton
    private lateinit var btnTrashTopProperties: MaterialButton
    private lateinit var titleGroup: View
    private lateinit var textScreenTitle: TextView
    private lateinit var textScreenSubtitle: TextView
    private lateinit var topNoticeSlot: FrameLayout

    private var selectionChrome: SelectionChrome? = null
    private var selectionActionsCard: MaterialCardView? = null
    private var selectionBar: MaterialCardView? = null
    private var defaultDrawerCd: CharSequence? = null

    private lateinit var bottomBar: View
    private lateinit var tabHome: View
    private lateinit var tabBrowse: View
    private lateinit var iconHome: ImageView
    private lateinit var iconBrowse: ImageView
    private lateinit var tabSearch: View
    private lateinit var iconSearch: ImageView

    private lateinit var selectionChip: MaterialCardView
    private lateinit var textSelectionCount: TextView

    private lateinit var fabColumn: View
    private lateinit var fabTrayWrap: View
    private lateinit var fabTray: FloatingActionButton
    private lateinit var textTrayBadge: TextView
    private lateinit var fabMain: FloatingActionButton

    /** Last tray state rendered, so the FAB icon/tint is only re-themed when the source changes. */
    private var renderedTrayKind: TrayFab.Kind? = null

    private var topNoticeCard: MaterialCardView? = null
    private var hideTopNoticeRunnable: Runnable? = null

    private val bottomAutoHide by lazy(LazyThreadSafetyMode.NONE) {
        BottomChromeAutoHide(
            bottomBar = bottomBar,
            tabHome = tabHome,
            tabBrowse = tabBrowse,
            tabSearch = tabSearch,
            fabColumn = fabColumn,
            fabMain = fabMain,
            fabTrayWrap = fabTrayWrap,
            fabTray = fabTray
        )
    }

    fun bindViews() {
        drawerLayout = activity.findViewById(R.id.drawer_layout)
        drawerHost = activity.findViewById(R.id.drawer_host)
        mainRoot = activity.findViewById(R.id.main_root)
        topBar = activity.findViewById(R.id.top_bar)
        fragmentContainer = activity.findViewById(R.id.fragment_container)

        btnDrawer = activity.findViewById(R.id.btn_drawer)
        topSearchRow = activity.findViewById(R.id.top_search_row)
        btnTopSearchBack = activity.findViewById(R.id.btn_top_search_back)
        editTopSearch = activity.findViewById(R.id.edit_top_search)
        btnTopSearchClear = activity.findViewById(R.id.btn_top_search_clear)
        topTitleSlot = activity.findViewById(R.id.top_title_slot)
        btnTopSearch = activity.findViewById(R.id.btn_top_search)
        btnTopSort = activity.findViewById(R.id.btn_top_sort)
        analyzerTopActions = activity.findViewById(R.id.analyzer_top_actions)
        btnAnalyzerSelect = activity.findViewById(R.id.btn_analyzer_select)
        btnAnalyzerRefresh = activity.findViewById(R.id.btn_analyzer_refresh)
        trashTopActions = activity.findViewById(R.id.trash_top_actions)
        btnTrashTopRestoreAll = activity.findViewById(R.id.btn_trash_top_restore_all)
        btnTrashTopEmpty = activity.findViewById(R.id.btn_trash_top_empty)
        btnTrashTopProperties = activity.findViewById(R.id.btn_trash_top_properties)
        titleGroup = activity.findViewById(R.id.title_group)
        textScreenTitle = activity.findViewById(R.id.text_screen_title)
        textScreenSubtitle = activity.findViewById(R.id.text_screen_subtitle)
        topNoticeSlot = activity.findViewById(R.id.top_notice_slot)

        bottomBar = activity.findViewById(R.id.bottom_bar)
        tabHome = activity.findViewById(R.id.tab_home)
        tabBrowse = activity.findViewById(R.id.tab_browse)
        iconHome = activity.findViewById(R.id.icon_home)
        iconBrowse = activity.findViewById(R.id.icon_browse)
        tabSearch = activity.findViewById(R.id.tab_search)
        iconSearch = activity.findViewById(R.id.icon_search_tab)

        selectionChip = activity.findViewById(R.id.selection_chip)
        textSelectionCount = activity.findViewById(R.id.text_selection_count)

        fabColumn = activity.findViewById(R.id.fab_column)
        fabTrayWrap = activity.findViewById(R.id.fab_tray_wrap)
        fabTray = activity.findViewById(R.id.fab_tray)
        textTrayBadge = activity.findViewById(R.id.text_tray_badge)
        fabMain = activity.findViewById(R.id.fab_main)
        defaultDrawerCd = btnDrawer.contentDescription

        if (activity.isPickerMode) {
            btnDrawer.setIconResource(R.drawable.ic_close)
            btnDrawer.contentDescription = activity.getString(android.R.string.cancel)
        }
    }

    fun applyWindowInsets() {
        val density = activity.resources.displayMetrics.density
        val topBaseHeight = (56 * density).toInt()
        val topBaseStart = topBar.paddingStart
        val topBaseEnd = topBar.paddingEnd
        val bottomOverlay = activity.findViewById<View>(R.id.bottom_overlay)

        ViewCompat.setOnApplyWindowInsetsListener(mainRoot) { _, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )

            (topBar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val wantedHeight = topBaseHeight + sys.top
                if (lp.height != wantedHeight) {
                    lp.height = wantedHeight
                    topBar.layoutParams = lp
                }
            }
            topBar.setPadding(
                topBaseStart + sys.left,
                sys.top,
                topBaseEnd + sys.right,
                0
            )

            (topNoticeSlot.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val wantedMargin = sys.top + topBaseHeight + (4 * density).toInt()
                if (lp.topMargin != wantedMargin) {
                    lp.topMargin = wantedMargin
                    topNoticeSlot.layoutParams = lp
                }
            }

            bottomOverlay?.setPadding(sys.left, 0, sys.right, sys.bottom)

            val containerBottom = if (activity.nav.currentScreen == Screen.ANALYZER) sys.bottom else 0
            if (fragmentContainer.paddingBottom != containerBottom ||
                fragmentContainer.paddingLeft != sys.left ||
                fragmentContainer.paddingRight != sys.right
            ) {
                fragmentContainer.setPadding(sys.left, 0, sys.right, containerBottom)
            }
            insets
        }
    }

    fun requestRootInsets() {
        if (::mainRoot.isInitialized) ViewCompat.requestApplyInsets(mainRoot)
    }

    fun wireChrome() {
        btnDrawer.setOnClickListener {
            if (activity.isPickerMode) {
                if (!activity.stepBack()) {
                    activity.setResult(AppCompatActivity.RESULT_CANCELED)
                    activity.finish()
                } else {
                    activity.syncBackCallback()
                }
                return@setOnClickListener
            }
            if (activity.isExternalCloseOnBack()) {
                if (!activity.stepBack()) {
                    activity.closeExternalSession()
                } else {
                    activity.syncBackCallback()
                }
                return@setOnClickListener
            }
            ensureDrawerInflated()
            drawerLayout.openDrawer(GravityCompat.START)
        }

        titleGroup.setOnClickListener {
            bottomAutoHide.show(animate = true)
            when (val frag = activity.currentFragment()) {
                is ListHost -> frag.scrollToTop()
                is AnalyzerFragment -> frag.scrollToTop()
                is AppsFragment -> frag.scrollToTop()
                else -> (frag?.view as? ScrollView)?.smoothScrollTo(0, 0)
            }
        }

        btnAnalyzerSelect.setOnClickListener {
            (activity.currentFragment() as? AnalyzerFragment)?.onTopSelectClicked()
        }
        btnAnalyzerRefresh.setOnClickListener {
            (activity.currentFragment() as? AnalyzerFragment)?.onTopRefreshClicked()
        }
        btnTrashTopRestoreAll.setOnClickListener {
            (activity.currentFragment() as? TrashFragment)?.let {
                if (it.isInsideFolder()) it.restoreCurrentFolder() else it.onTopRestoreAllClicked()
            }
        }
        btnTrashTopEmpty.setOnClickListener {
            (activity.currentFragment() as? TrashFragment)?.let {
                if (it.isInsideFolder()) it.deleteCurrentFolder() else it.onTopEmptyClicked()
            }
        }

        btnTrashTopProperties.setOnClickListener {
            (activity.currentFragment() as? TrashFragment)?.showCurrentFolderProperties()
        }
        btnTopSearch.setOnClickListener { openTopSearch() }
        btnTopSearchBack.setOnClickListener { closeTopSearch(notifyFragment = true) }
        btnTopSearchClear.setOnClickListener {
            editTopSearch.setText("")
            editTopSearch.requestFocus()
        }
        editTopSearch.setOnEditorActionListener { v, actionId, event ->
            val isEnter = event != null && event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                true
            } else {
                false
            }
        }
        editTopSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                btnTopSearchClear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                if (!isTopSearchOpen) return
                when (val frag = activity.currentFragment()) {
                    is VaultFragment -> frag.setSearchQuery(q)
                    is AppsFragment -> frag.setSearchQuery(q)
                }
            }
        })

        btnTopSort.setOnClickListener {
            when (activity.nav.currentScreen) {
                Screen.APPS -> Unit
                Screen.VAULT -> (activity.currentFragment() as? VaultFragment)?.openSortMenu()
                Screen.TRASH -> (activity.currentFragment() as? TrashFragment)?.openSortMenu(btnTopSort)
                else -> activity.nav.browse()?.openSortMenu(btnTopSort)
            }
        }

        tabHome.setOnClickListener {
            activity.clearExternalCloseOnBack()
            if (activity.nav.currentScreen == Screen.HOME) {
                (activity.currentFragment() as? HomeFragment)?.refresh()
            } else {
                activity.goToHome()
            }
        }
        tabBrowse.setOnClickListener {
            activity.clearExternalCloseOnBack()
            activity.goToBrowse(resetToRoot = activity.nav.currentScreen == Screen.BROWSE)
        }
        tabSearch.setOnClickListener { OmniSearch.show(activity) }

        selectionChip.setOnClickListener {
            if (activity.hasActiveSelection()) activity.endSelection()
        }

        val quickPasteOrBrowse = View.OnLongClickListener {
            val fb = activity.folderBrowse()
            if (activity.nav.currentScreen == Screen.BROWSE && fb != null &&
                !fb.isShowingArchive() && !fb.isShowingCategoryOrAlbum()
            ) {
                activity.pasteHere(fb.currentDirectory())
            } else {
                activity.goToBrowse(resetToRoot = false)
            }
            true
        }
        fabTray.setOnClickListener {
            val kind = TrayFab.kindOf(FileOps.clipboard.size, DropBasket.count(activity)) ?: return@setOnClickListener
            TrayFab.onClick(activity, kind)
        }
        fabTray.setOnLongClickListener {
            val kind = TrayFab.kindOf(FileOps.clipboard.size, DropBasket.count(activity))
            if (kind == TrayFab.Kind.BASKET) {
                val items = DropBasket.items(activity)
                if (items.isNotEmpty()) WifiTransferSheet.show(activity, items)
            } else {
                quickPasteOrBrowse.onLongClick(it)
            }
            true
        }
        fabMain.setOnClickListener {
            if (activity.nav.currentScreen == Screen.VAULT) {
                activity.onFabMainClicked()
            } else if (activity.folderBrowse()?.isShowingArchive() == true) {
                activity.onFabMainClicked()
            } else {
                showFabActionsSheet()
            }
        }
    }

    /** Actions for creating files and opening the Drop Basket. */
    fun showFabActionsSheet() {
        val entries = listOf(
            SheetMenu.Entry(
                activity.getString(R.string.action_new_folder),
                R.drawable.ic_folder_new
            ) {
                MainDialogs.showNameDialog(
                    act = activity,
                    title = activity.getString(R.string.title_new_folder),
                    hint = activity.getString(R.string.hint_folder_name),
                    contextDir = activity.browseDir,
                    iconRes = R.drawable.ic_folder_new,
                    showExtensionBox = false
                ) { raw ->
                    val clean = FileOps.sanitizeName(raw)
                    if (clean.isNotEmpty() && FileOps.createFolder(activity.browseDir, clean)) {
                        activity.syncIndex()
                        activity.refreshCurrent()
                        activity.showSnackbar(activity.getString(R.string.msg_created_named, clean))
                    } else {
                        activity.showSnackbar(activity.getString(R.string.msg_create_failed_named, raw))
                    }
                }
            },
            SheetMenu.Entry(
                activity.getString(R.string.action_new_file),
                R.drawable.ic_doc
            ) {
                MainDialogs.showNameDialog(
                    act = activity,
                    title = activity.getString(R.string.title_new_file),
                    initial = "",
                    hint = activity.getString(R.string.hint_file_name),
                    contextDir = activity.browseDir,
                    iconRes = R.drawable.ic_doc,
                    showExtensionBox = false
                ) { fullName ->
                    val clean = FileOps.sanitizeName(fullName)
                    if (clean.isNotEmpty() && FileOps.createFile(activity.browseDir, clean)) {
                        activity.syncIndex()
                        activity.refreshCurrent()
                        if (clean.startsWith(".") && !activity.prefs.showHidden) {
                            activity.showSnackbar(
                                activity.getString(R.string.msg_dotfile_created_hidden, clean),
                                activity.getString(R.string.action_reveal_hidden)
                            ) {
                                activity.prefs.showHidden = true
                                activity.refreshCurrent()
                            }
                        } else {
                            activity.showSnackbar(activity.getString(R.string.msg_created_named, clean))
                        }
                    } else {
                        activity.showSnackbar(activity.getString(R.string.msg_create_failed_named, fullName))
                    }
                }
            },
            SheetMenu.Entry(
                activity.getString(R.string.basket_title),
                R.drawable.ic_basket
            ) {
                DropBasketSheet.show(activity)
            }
        )
        SheetMenu.show(activity, activity.getString(R.string.action_more_actions), entries)
    }

    fun wireDrawer() {
        if (activity.isPickerMode) {
            drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)
            return
        }
        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                if (navigationView == null && slideOffset > 0f) {
                    ensureDrawerInflated()
                }
            }
            override fun onDrawerOpened(drawerView: View) = activity.syncBackCallback()
            override fun onDrawerClosed(drawerView: View) = activity.syncBackCallback()
        })
    }

    fun isDrawerOpen(): Boolean =
        ::drawerLayout.isInitialized && drawerLayout.isDrawerOpen(GravityCompat.START)

    fun closeDrawer() {
        if (::drawerLayout.isInitialized) drawerLayout.closeDrawer(GravityCompat.START)
    }

    fun ensureDrawerInflated(): NavigationView {
        navigationView?.let { return it }
        val nav = LayoutInflater.from(activity)
            .inflate(R.layout.include_drawer_nav, drawerHost, false) as NavigationView
        drawerHost.addView(nav)
        navigationView = nav

        val density = activity.resources.displayMetrics.density
        val header = nav.getHeaderView(0)
        val headerBaseTop = header?.paddingTop ?: (20 * density).toInt()
        val navBaseBottom = nav.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(nav) { view, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            header?.setPadding(
                header.paddingLeft,
                headerBaseTop + sys.top,
                header.paddingRight,
                header.paddingBottom
            )
            view.setPadding(
                view.paddingLeft,
                0,
                view.paddingRight,
                navBaseBottom + sys.bottom
            )
            insets
        }

        nav.setNavigationItemSelectedListener { item ->
            drawerLayout.closeDrawer(GravityCompat.START)
            when (item.itemId) {
                R.id.nav_home -> activity.goToHome()
                R.id.nav_browse -> activity.goToBrowse(resetToRoot = true)
                R.id.nav_analyzer -> activity.goToAnalyzer("overview")
                R.id.nav_wifi_transfer -> {
                    activity.openWifiTransfer()
                    return@setNavigationItemSelectedListener false
                }
                R.id.nav_vault -> {
                    activity.goToVault()
                    return@setNavigationItemSelectedListener false
                }
                R.id.nav_remote -> activity.goToRemote()
                R.id.nav_apps -> activity.goToApps()
                R.id.nav_trash -> activity.goToTrash()
                R.id.nav_settings -> activity.goToSettings()
                else -> return@setNavigationItemSelectedListener false
            }
            true
        }

        syncDrawerChecked()
        ViewCompat.requestApplyInsets(nav)
        updateDrawerStorage()
        return nav
    }

    fun syncDrawerChecked() {
        val nav = navigationView ?: return
        val itemId = when (activity.nav.currentScreen) {
            Screen.HOME, Screen.CATEGORY_VIEW -> R.id.nav_home
            Screen.BROWSE -> R.id.nav_browse
            Screen.ANALYZER -> R.id.nav_analyzer
            Screen.VAULT -> R.id.nav_vault
            Screen.REMOTE -> R.id.nav_remote
            Screen.APPS -> R.id.nav_apps
            Screen.TRASH -> R.id.nav_trash
            Screen.SETTINGS -> R.id.nav_settings
        }
        nav.setCheckedItem(itemId)
    }

    fun updateDrawerStorage() {
        val nav = navigationView ?: return
        val header = nav.getHeaderView(0) ?: return
        val textStorage = header.findViewById<TextView>(R.id.drawer_storage_text) ?: return
        val barStorage = header.findViewById<LinearProgressIndicator>(R.id.drawer_storage_bar)
        AppExecutors.io {
            val stats = FileUtils.storageStats()
            val pct = if (stats.totalBytes > 0L) {
                ((stats.usedBytes * 100L) / stats.totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }
            val text = if (stats.totalBytes > 0L) {
                "${FileUtils.formatSize(stats.freeBytes)} ${activity.getString(R.string.storage_free)} · " +
                    "${FileUtils.formatSize(stats.usedBytes)} / ${FileUtils.formatSize(stats.totalBytes)}"
            } else {
                activity.getString(R.string.storage_internal)
            }
            activity.runOnUiThread {
                if (!activity.isDestroyed) {
                    textStorage.text = text
                    barStorage?.setProgressCompat(pct, true)
                }
            }
        }
    }

    fun currentScreenTitle(): String = textScreenTitle.text?.toString().orEmpty()

    fun setRawScreenTitle(title: String) {
        textScreenTitle.text = title
    }

    fun setScreenTitle(title: String) {
        textScreenTitle.text = title
        textScreenTitle.ellipsize = TextUtils.TruncateAt.END
        textScreenTitle.setTextSize(
            TypedValue.COMPLEX_UNIT_PX,
            activity.resources.getDimension(R.dimen.text_headline)
        )
        textScreenSubtitle.visibility = View.GONE
    }

    fun setAnalyzerHeader(
        title: String,
        subtitle: String? = null,
        truncateStart: Boolean = false,
        showSelectButton: Boolean = false,
        hasSelection: Boolean = false
    ) {
        if (activity.nav.currentScreen != Screen.ANALYZER) return
        textScreenTitle.text = title
        textScreenTitle.ellipsize = if (truncateStart) {
            TextUtils.TruncateAt.START
        } else {
            TextUtils.TruncateAt.END
        }

        if (!subtitle.isNullOrBlank()) {
            textScreenTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            textScreenSubtitle.text = subtitle
            textScreenSubtitle.visibility = View.VISIBLE
        } else {
            textScreenTitle.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                activity.resources.getDimension(R.dimen.text_headline)
            )
            textScreenSubtitle.visibility = View.GONE
        }

        analyzerTopActions.visibility = View.VISIBLE

        if (showSelectButton) {
            btnAnalyzerSelect.visibility = View.VISIBLE
            btnAnalyzerSelect.setIconResource(
                if (hasSelection) R.drawable.ic_close else R.drawable.ic_select_all
            )
            btnAnalyzerSelect.contentDescription = activity.getString(
                if (hasSelection) android.R.string.cancel else R.string.analyzer_select_all
            )
        } else {
            btnAnalyzerSelect.visibility = View.GONE
        }

        btnAnalyzerRefresh.visibility = if (hasSelection) View.GONE else View.VISIBLE
    }

    fun openTopSearch() {
        val cur = activity.nav.currentScreen
        if (cur != Screen.VAULT && cur != Screen.APPS) return
        isTopSearchOpen = true
        editTopSearch.hint = activity.getString(
            if (cur == Screen.VAULT) R.string.vault_search_hint else R.string.apps_search_hint
        )
        syncChrome()
        editTopSearch.requestFocus()
        editTopSearch.post {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(editTopSearch, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun closeTopSearch(notifyFragment: Boolean = true) {
        val hadText = !editTopSearch.text.isNullOrEmpty()
        if (!isTopSearchOpen && !hadText) return
        isTopSearchOpen = false
        if (hadText) editTopSearch.setText("")
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(editTopSearch.windowToken, 0)
        editTopSearch.clearFocus()
        if (notifyFragment) {
            when (val frag = activity.currentFragment()) {
                is VaultFragment -> frag.setSearchQuery("")
                is AppsFragment -> frag.setSearchQuery("")
            }
        }
        syncChrome()
    }

    fun blurTopSearchIfNeeded() {
        if (!isTopSearchOpen) return
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(editTopSearch.windowToken, 0)
        editTopSearch.clearFocus()
    }

    private fun syncVaultWindowSecurity() {
        if (activity.nav.currentScreen == Screen.VAULT) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun syncChrome() {
        syncVaultWindowSecurity()
        val selecting = activity.hasActiveSelection()
        val cur = activity.nav.currentScreen
        val onHome = cur == Screen.HOME
        val onFolderBrowse = cur == Screen.BROWSE
        val onCategoryView = cur == Screen.CATEGORY_VIEW
        val onAnalyzer = cur == Screen.ANALYZER
        val onTrash = cur == Screen.TRASH
        val onVault = cur == Screen.VAULT
        val onApps = cur == Screen.APPS
        val showingSearchFlip = isTopSearchOpen && (onVault || onApps) && !selecting
        val b = activity.nav.browse()

        if (!onAnalyzer) {
            analyzerTopActions.visibility = View.GONE
            textScreenTitle.ellipsize = TextUtils.TruncateAt.END
            val pickerSub = activity.pickerTopSubtitle(onHome)
            if (pickerSub != null) {
                textScreenTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
                textScreenSubtitle.text = pickerSub
                textScreenSubtitle.visibility = View.VISIBLE
            } else {
                textScreenSubtitle.visibility = View.GONE
                textScreenTitle.setTextSize(
                    TypedValue.COMPLEX_UNIT_PX,
                    activity.resources.getDimension(R.dimen.text_headline)
                )
            }
        } else {
            analyzerTopActions.visibility = View.VISIBLE
        }

        val extClose = activity.isExternalCloseOnBack()
        val pickerAtRoot = activity.isPickerMode && onHome
        btnDrawer.setIconResource(
            when {
                pickerAtRoot -> R.drawable.ic_close
                activity.isPickerMode || extClose -> R.drawable.ic_back
                else -> R.drawable.ic_menu
            }
        )
        btnDrawer.contentDescription = when {
            pickerAtRoot -> activity.getString(android.R.string.cancel)
            activity.isPickerMode || extClose -> activity.getString(R.string.action_back)
            else -> defaultDrawerCd
        }
        topSearchRow.visibility = if (showingSearchFlip) View.VISIBLE else View.GONE
        btnDrawer.visibility = if (selecting || showingSearchFlip) View.GONE else View.VISIBLE
        topTitleSlot.visibility = if (showingSearchFlip) View.GONE else View.VISIBLE
        titleGroup.visibility = if (selecting || showingSearchFlip) View.GONE else View.VISIBLE
        selectionChip.visibility = if (selecting) View.VISIBLE else View.GONE
        drawerLayout.setDrawerLockMode(
            if (selecting || showingSearchFlip || activity.isPickerMode || extClose) {
                DrawerLayout.LOCK_MODE_LOCKED_CLOSED
            } else {
                DrawerLayout.LOCK_MODE_UNLOCKED
            }
        )

        tabHome.isSelected = onHome
        iconHome.visibility = if (onHome) View.VISIBLE else View.GONE
        tabBrowse.isSelected = onFolderBrowse
        iconBrowse.visibility = if (onFolderBrowse) View.VISIBLE else View.GONE
        val onSearch = OmniSearch.isShowing()
        tabSearch.isSelected = onSearch
        iconSearch.visibility = if (onSearch) View.VISIBLE else View.GONE

        val onSecondaryTool = onTrash || onVault || onApps ||
            cur == Screen.REMOTE || cur == Screen.SETTINGS
        val nextBottomMode = when {
            onAnalyzer -> 0
            selecting -> 2
            onSecondaryTool -> 0
            else -> 1
        }
        if (nextBottomMode == 2) {
            ensureSelectionViews()
            selectionBar?.visibility = View.VISIBLE
        } else {
            selectionBar?.visibility = View.GONE
        }

        val vault = if (onVault) activity.currentFragment() as? VaultFragment else null
        val trashFrag = if (onTrash) activity.currentFragment() as? TrashFragment else null
        val insideTrashFolder = trashFrag?.isInsideFolder() == true
        trashTopActions.visibility =
            if (onTrash && !selecting && (insideTrashFolder || trashFrag?.hasEntries() == true)) View.VISIBLE else View.GONE
        btnTrashTopProperties.visibility = if (insideTrashFolder) View.VISIBLE else View.GONE
        btnTrashTopRestoreAll.contentDescription = activity.getString(if (insideTrashFolder) R.string.action_restore else R.string.trash_restore_all)
        btnTrashTopEmpty.contentDescription = activity.getString(if (insideTrashFolder) R.string.action_delete_forever else R.string.trash_empty_action)

        if (!selecting && !showingSearchFlip) {
            btnTopSearch.visibility = if (onVault || onApps) View.VISIBLE else View.GONE
            btnTopSort.visibility =
                if (((onFolderBrowse || onCategoryView) && b != null) || onTrash || vault != null) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
        } else {
            btnTopSearch.visibility = View.GONE
            btnTopSort.visibility = View.GONE
        }

        val fb = activity.folderBrowse()
        val inArchive = onFolderBrowse && fb != null && fb.isShowingArchive()
        val showMainFab = !activity.isPickerMode && (
            inArchive ||
                (onFolderBrowse && fb != null && !selecting) ||
                (vault != null && !selecting && !showingSearchFlip)
            )
        val clipCount = FileOps.clipboard.size
        val basketCount = DropBasket.count(activity)
        val trayKind = if (activity.isPickerMode || selecting || showingSearchFlip ||
            !(onHome || onFolderBrowse || onCategoryView)
        ) {
            null
        } else {
            TrayFab.kindOf(clipCount, basketCount)
        }
        val showTrayFab = trayKind != null
        fabTrayWrap.visibility = if (showTrayFab) View.VISIBLE else View.GONE
        if (trayKind != null) {
            val total = when (trayKind) {
                TrayFab.Kind.CLIPBOARD -> clipCount
                TrayFab.Kind.BASKET -> basketCount
                TrayFab.Kind.BOTH -> clipCount + basketCount
            }
            val wantedIcon = TrayFab.iconFor(trayKind)
            if (renderedTrayKind != trayKind) {
                renderedTrayKind = trayKind
                fabTray.setImageResource(wantedIcon)
                val (containerAttr, onAttr) = TrayFab.colorAttrs(trayKind)
                fabTray.backgroundTintList = ColorStateList.valueOf(
                    ThemeHelper.resolveColor(activity, containerAttr)
                )
                fabTray.imageTintList = ColorStateList.valueOf(
                    ThemeHelper.resolveColor(activity, onAttr)
                )
                fabTray.contentDescription = TrayFab.contentDescription(activity, trayKind)
            }
            textTrayBadge.text = if (total > 99) "99+" else total.toString()
        } else {
            renderedTrayKind = null
        }

        fabMain.setImageResource(if (inArchive) R.drawable.ic_extract else R.drawable.ic_add)
        fabMain.contentDescription = when {
            inArchive -> activity.getString(R.string.action_extract)
            vault != null -> "Add files"
            else -> activity.getString(R.string.action_more_actions)
        }
        (fabMain.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val gap = if (showTrayFab && showMainFab) {
                (8 * activity.resources.displayMetrics.density).toInt()
            } else {
                0
            }
            if (lp.topMargin != gap) {
                lp.topMargin = gap
                fabMain.layoutParams = lp
            }
        }
        fabMain.visibility = if (showMainFab) View.VISIBLE else View.GONE

        val autoHideContextKey = buildString {
            append(cur.name).append('|')
            append(b?.currentDirectory()?.absolutePath.orEmpty()).append('|')
            append(b?.currentArchiveFile()?.absolutePath.orEmpty()).append('|')
            append(b?.isShowingCategoryOrAlbum() == true).append('|')
            append(selecting).append('|')
            append(clipCount > 0).append('|')
            append(basketCount > 0)
        }
        bottomAutoHide.syncFromChrome(
            contextKey = autoHideContextKey,
            showBottomBar = nextBottomMode == 1,
            showAnyFab = showMainFab || showTrayFab,
            selecting = selecting
        )
        SupaBeamRadarBanner.syncVisibility(activity)
        activity.syncBackCallback()
    }

    fun onContentScrolled(dy: Int, atTop: Boolean = false, atBottom: Boolean = false) {
        if (!::bottomBar.isInitialized || !::fabColumn.isInitialized) return
        bottomAutoHide.onScrolled(dy = dy, atTop = atTop, atBottom = atBottom)
    }

    private fun ensureSelectionViews(): SelectionChrome {
        selectionChrome?.let { return it }
        val topCard = (activity.findViewById<View>(R.id.selection_actions_card)
            ?: activity.findViewById<ViewStub>(R.id.stub_selection_top)?.inflate()) as MaterialCardView
        val bottomCard = (activity.findViewById<View>(R.id.selection_bar)
            ?: activity.findViewById<ViewStub>(R.id.stub_selection_bottom)?.inflate()) as MaterialCardView

        selectionActionsCard = topCard
        selectionBar = bottomCard

        val chrome = SelectionChrome(
            activity = activity,
            topCard = topCard,
            bottomCard = bottomCard,
            countText = textSelectionCount,
            currentSelection = activity::currentSelection,
            clearSelection = activity::endSelection,
            onSelectAll = {
                val host = activity.currentFragment() as? ListHost
                if (host != null) host.selectAll()
                else activity.showSnackbar(activity.getString(R.string.msg_select_all_works_in_a_file_list))
            },
            onSelectSimilar = {
                val host = activity.currentFragment() as? ListHost
                val count = host?.selectSimilar() ?: 0
                if (count == 0) activity.showSnackbar(activity.getString(R.string.msg_nothing_similar_here))
            },
            isOnTrash = { activity.nav.currentScreen == Screen.TRASH },
            isOnVault = { activity.nav.currentScreen == Screen.VAULT },
            isOnApps = { activity.nav.currentScreen == Screen.APPS },
            isInArchive = {
                activity.nav.currentScreen == Screen.BROWSE &&
                    activity.folderBrowse()?.isShowingArchive() == true
            },
            onExtractInArchive = { activity.folderBrowse()?.extractSelectedArchiveItems() },
            onVaultInfo = { (activity.currentFragment() as? VaultFragment)?.showSelectedProperties() },
            onAppsShare = { (activity.currentFragment() as? AppsFragment)?.shareSelected() },
            onAppsBeam = { (activity.currentFragment() as? AppsFragment)?.beamSelected() },
            onAppsInfo = { (activity.currentFragment() as? AppsFragment)?.showSelectedInfo() },
            onAppsDelete = { (activity.currentFragment() as? AppsFragment)?.uninstallSelected() },
            onRestore = {
                when (activity.nav.currentScreen) {
                    Screen.VAULT -> (activity.currentFragment() as? VaultFragment)?.restoreSelected()
                    else -> activity.restoreItemsFromTrash(activity.currentSelection())
                }
            },
            onVaultDelete = { (activity.currentFragment() as? VaultFragment)?.deleteSelected() },
            canLocate = {
                activity.nav.currentScreen == Screen.CATEGORY_VIEW ||
                    (activity.nav.currentScreen == Screen.BROWSE &&
                        activity.nav.browse()?.isShowingCategoryOrAlbum() == true)
            },
            onLocateSingle = { single ->
                val parent = File(single.path).parentFile
                if (parent != null) {
                    activity.endSelection()
                    activity.openPathInBrowser(parent.absolutePath)
                }
            }
        )
        selectionChrome = chrome
        return chrome
    }

    fun applySelectionChrome(items: List<FileItem>, origin: MainActivity.SelectionOrigin) {
        if (items.isEmpty()) {
            selectionActionsCard?.visibility = View.GONE
            return
        }
        ensureSelectionViews().applyState(items, origin)
    }

    fun isTopNoticeVisible(): Boolean = topNoticeCard?.visibility == View.VISIBLE

    fun showNotice(
        message: String,
        actionLabel: String?,
        error: Boolean,
        iconRes: Int,
        action: (() -> Unit)?
    ) {
        activity.runOnUiThread {
            if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
            if (OmniSearch.showNoticeIfOpen(message, actionLabel, error, iconRes, action)) {
                return@runOnUiThread
            }
            val slot = topNoticeSlot
            hideTopNoticeRunnable?.let { mainHandler.removeCallbacks(it) }

            var card = topNoticeCard
            if (card == null || card.parent !== slot) {
                slot.removeAllViews()
                card = LayoutInflater.from(activity)
                    .inflate(R.layout.chip_notice, slot, false) as MaterialCardView
                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL
                )
                slot.addView(card, lp)
                topNoticeCard = card
            }

            Notify.bindCard(
                card = card,
                themeRef = slot,
                message = message,
                actionLabel = actionLabel,
                error = error,
                iconRes = iconRes,
                action = action,
                onDismiss = ::dismissTopNotice
            )

            card.visibility = View.VISIBLE
            SupaBeamRadarBanner.syncVisibility(activity)
            val duration = if (!actionLabel.isNullOrBlank() && action != null) 4500L else 2800L
            val task = Runnable { dismissTopNotice() }
            hideTopNoticeRunnable = task
            mainHandler.postDelayed(task, duration)
        }
    }

    fun dismissTopNotice() {
        hideTopNoticeRunnable?.let { mainHandler.removeCallbacks(it) }
        hideTopNoticeRunnable = null
        topNoticeCard?.let { card ->
            card.visibility = View.GONE
            SupaBeamRadarBanner.syncVisibility(activity)
        }
    }
}

