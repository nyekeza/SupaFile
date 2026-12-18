package com.supafile.app.ui

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentTransaction
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.Archives
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.Repo
import com.supafile.app.engine.VaultManager
import com.supafile.app.model.Category
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.BiometricAuth
import java.io.File

/**
 * Fragment navigation & back-stack controller for [MainActivity].
 *
 * Keeps `HomeFragment` and `BrowseFragment` alive via `show`/`hide` for zero-delay
 * primary switches while mounting secondary drawer destinations (`Analyzer`, `Vault`,
 * `Remote`, `Apps`, `Trash`, `Settings`, `Category`) in `TAG_SECONDARY`.
 */
internal class MainNavigationController(
    private val activity: MainActivity
) {
    enum class Screen {
        HOME, BROWSE, CATEGORY_VIEW, TRASH, SETTINGS, ANALYZER, VAULT, APPS, REMOTE
    }

    var currentScreen: Screen = Screen.HOME
        private set

    var homeFragment: HomeFragment? = null
        private set

    var browseFragment: BrowseFragment? = null
        private set

    private var categoryReturnToAnalyzer: Boolean = false
    private var archiveReturnToAnalyzer: Boolean = false
    private var archiveReturnCategory: Category? = null
    private var committingFragment: Boolean = false

    private val fm get() = activity.supportFragmentManager

    fun getOrCreateHome(): HomeFragment =
        (homeFragment
            ?: fm.findFragmentByTag(TAG_HOME) as? HomeFragment
            ?: HomeFragment()).also { homeFragment = it }

    fun getOrCreateBrowse(): BrowseFragment =
        (browseFragment
            ?: fm.findFragmentByTag(TAG_BROWSE) as? BrowseFragment
            ?: BrowseFragment()).also { browseFragment = it }

    fun currentFragment(): Fragment? = when (currentScreen) {
        Screen.HOME -> homeFragment ?: fm.findFragmentByTag(TAG_HOME)
        Screen.BROWSE -> browseFragment ?: fm.findFragmentByTag(TAG_BROWSE)
        else -> fm.findFragmentByTag(TAG_SECONDARY)
    }

    fun browse(): BrowseFragment? = when (currentScreen) {
        Screen.BROWSE -> browseFragment ?: fm.findFragmentByTag(TAG_BROWSE) as? BrowseFragment
        Screen.CATEGORY_VIEW -> fm.findFragmentByTag(TAG_SECONDARY) as? BrowseFragment
        else -> null
    }

    fun folderBrowse(): BrowseFragment? =
        if (currentScreen == Screen.BROWSE) {
            browseFragment ?: fm.findFragmentByTag(TAG_BROWSE) as? BrowseFragment
        } else {
            null
        }

    fun isActiveBrowser(frag: BrowseFragment): Boolean = browse() === frag

    fun restoreFromSavedState(savedInstanceState: Bundle): String {
        homeFragment = fm.findFragmentByTag(TAG_HOME) as? HomeFragment
        browseFragment = fm.findFragmentByTag(TAG_BROWSE) as? BrowseFragment
        savedInstanceState.getString(KEY_BROWSE_DIR)?.let { path ->
            val dir = File(path)
            if (dir.exists() && dir.isDirectory) activity.browseDir = dir
        }
        archiveReturnCategory = savedInstanceState.getString(KEY_ARCHIVE_RETURN_CATEGORY)
            ?.let { runCatching { Category.valueOf(it) }.getOrNull() }
        val restoredScreen = savedInstanceState.getString(KEY_SCREEN)
            ?.let { runCatching { Screen.valueOf(it) }.getOrNull() }
            ?: Screen.HOME
        val title = if (restoredScreen == Screen.VAULT && !BiometricAuth.hasRecentSession()) {
            currentScreen = Screen.HOME
            homeTitle()
        } else {
            currentScreen = restoredScreen
            savedInstanceState.getString(KEY_SCREEN_TITLE) ?: homeTitle()
        }
        reconcileRestoredFragments()
        return title
    }

    fun saveState(outState: Bundle, screenTitle: String, externalCloseOnBack: Boolean) {
        val savedScreen = if (currentScreen == Screen.VAULT && !activity.isChangingConfigurations) {
            Screen.HOME.name
        } else {
            currentScreen.name
        }
        outState.putString(KEY_SCREEN, savedScreen)
        outState.putString(KEY_BROWSE_DIR, activity.browseDir.absolutePath)
        outState.putString(KEY_SCREEN_TITLE, screenTitle)
        outState.putBoolean(KEY_EXTERNAL_CLOSE_ON_BACK, externalCloseOnBack)
        archiveReturnCategory?.let { outState.putString(KEY_ARCHIVE_RETURN_CATEGORY, it.name) }
    }

    fun readSavedExternalCloseOnBack(savedInstanceState: Bundle): Boolean =
        savedInstanceState.getBoolean(KEY_EXTERNAL_CLOSE_ON_BACK, false)

    fun prewarmBrowseIfNeeded() {
        if (activity.isFinishing || activity.isDestroyed || fm.isStateSaved) return
        val existing = fm.findFragmentByTag(TAG_BROWSE) as? BrowseFragment
        if (existing == null) {
            val b = getOrCreateBrowse()
            val ft = fm.beginTransaction()
                .add(R.id.fragment_container, b, TAG_BROWSE)
                .hide(b)
            commitTransaction(ft)
            b.preloadIfNeeded()
        }
    }

    fun lockVaultSession() {
        BiometricAuth.invalidateSession()
        val appCtx = activity.applicationContext
        AppExecutors.io {
            VaultManager.wipeSessionTempFiles(appCtx)
        }
    }

    fun refreshHomeIfCached() {
        (homeFragment ?: fm.findFragmentByTag(TAG_HOME) as? HomeFragment)
            ?.takeIf { it.isAdded }
            ?.refresh()
    }

    fun refreshBackgroundPrimaryFragments(current: Fragment?) {
        browseFragment?.takeIf { it !== current && it.isAdded }?.refresh(silent = true)
        homeFragment?.takeIf { it !== current && it.isAdded }?.refresh()
    }

    /**
     * Unified in-app back handler driven by Android's default system Back navigation.
     * Returns true if an in-app back step was handled, false when already at idle Home.
     */
    fun stepBack(externalCloseOnBack: Boolean): Boolean {
        if (activity.chrome.isDrawerOpen()) {
            activity.chrome.closeDrawer()
            return true
        }
        if (activity.hasActiveSelection()) {
            activity.endSelection()
            return true
        }
        if (activity.chrome.isTopSearchOpen) {
            activity.chrome.closeTopSearch(notifyFragment = true)
            return true
        }
        if (currentScreen == Screen.TRASH && (currentFragment() as? TrashFragment)?.stepBack() == true) {
            activity.chrome.syncChrome()
            return true
        }
        if (currentScreen == Screen.APPS) {
            val apps = currentFragment() as? AppsFragment
            if (apps != null && apps.stepBack()) {
                activity.chrome.syncChrome()
                return true
            }
        }
        if (currentScreen == Screen.ANALYZER) {
            val analyzer = currentFragment() as? AnalyzerFragment
            if (analyzer != null && analyzer.stepBack()) {
                activity.chrome.syncChrome()
                return true
            }
        }
        if (currentScreen == Screen.REMOTE) {
            val remote = currentFragment() as? RemoteFragment
            if (remote != null && remote.stepBack()) {
                activity.chrome.syncChrome()
                return true
            }
        }
        if (currentScreen == Screen.VAULT) {
            val vault = currentFragment() as? VaultFragment
            if (vault != null && vault.stepBack()) {
                activity.chrome.syncChrome()
                return true
            }
        }
        if (currentScreen == Screen.CATEGORY_VIEW) {
            val catBrowser = currentFragment() as? BrowseFragment
            if (catBrowser != null && catBrowser.backOutOfArchive()) {
                activity.chrome.syncChrome()
                return true
            }
            if (catBrowser != null && catBrowser.backOutOfAlbum()) {
                activity.chrome.syncChrome()
                return true
            }
            if (categoryReturnToAnalyzer) {
                categoryReturnToAnalyzer = false
                goToAnalyzer("overview")
            } else {
                goToHome()
            }
            return true
        }
        val b = folderBrowse()
        if (currentScreen == Screen.BROWSE && b != null) {
            val wasInArchive = b.isShowingArchive()
            if (b.backOutOfArchive()) {
                if (wasInArchive && !b.isShowingArchive()) {
                    if (externalCloseOnBack) {
                        activity.closeExternalSession()
                        return true
                    }
                    val returnCat = archiveReturnCategory
                    if (returnCat != null) {
                        archiveReturnCategory = null
                        openCategory(returnCat)
                        return true
                    }
                    if (archiveReturnToAnalyzer) {
                        archiveReturnToAnalyzer = false
                        goToAnalyzer("overview")
                        return true
                    }
                }
                activity.chrome.syncChrome()
                return true
            }
            if (externalCloseOnBack) {
                activity.closeExternalSession()
                return true
            }
            val parent = parentWithinStorageRoot(b.currentDirectory())
            if (parent != null) {
                b.setDirectory(parent)
                activity.chrome.syncChrome()
                return true
            }
            goToHome()
            return true
        }
        if (externalCloseOnBack) {
            activity.closeExternalSession()
            return true
        }
        if (currentScreen != Screen.HOME) {
            goToHome()
            return true
        }
        return false
    }

    private fun cancelFragmentWork(fragment: Fragment?) {
        when (fragment) {
            is BrowseFragment -> fragment.cancelPendingWork()
            is TrashFragment -> fragment.cancelPendingWork()
            is AnalyzerFragment -> fragment.cancelPendingWork()
            is VaultFragment -> fragment.cancelPendingWork()
            is AppsFragment -> fragment.cancelPendingWork()
            is RemoteFragment -> fragment.cancelPendingWork()
        }
    }

    private fun commitTransaction(ft: FragmentTransaction) {
        ft.setReorderingAllowed(true)
        if (!committingFragment) {
            committingFragment = true
            try {
                ft.commitNowAllowingStateLoss()
            } finally {
                committingFragment = false
            }
        } else {
            ft.commitAllowingStateLoss()
        }
    }

    private fun resetViewTransform(view: View?) {
        val v = view ?: return
        v.animate().cancel()
        v.alpha = 1f
        v.translationX = 0f
    }

    fun reconcileRestoredFragments() {
        val home = fm.findFragmentByTag(TAG_HOME)
        val br = fm.findFragmentByTag(TAG_BROWSE)
        val sec = fm.findFragmentByTag(TAG_SECONDARY)
        val ft = fm.beginTransaction()
        when (currentScreen) {
            Screen.HOME -> {
                sec?.let { ft.remove(it) }
                br?.takeIf { !it.isHidden }?.let { ft.hide(it) }
                if (home != null && home.isHidden) ft.show(home)
                else if (home == null) ft.add(R.id.fragment_container, getOrCreateHome(), TAG_HOME)
            }
            Screen.BROWSE -> {
                sec?.let { ft.remove(it) }
                home?.takeIf { !it.isHidden }?.let { ft.hide(it) }
                if (br != null && br.isHidden) ft.show(br)
                else if (br == null) ft.add(R.id.fragment_container, getOrCreateBrowse(), TAG_BROWSE)
            }
            else -> {
                home?.takeIf { !it.isHidden }?.let { ft.hide(it) }
                br?.takeIf { !it.isHidden }?.let { ft.hide(it) }
                sec?.takeIf { it.isHidden }?.let { ft.show(it) }
            }
        }
        commitTransaction(ft)
    }

    private fun showPrimaryScreen(
        target: Screen,
        title: String,
        prepareBrowse: ((BrowseFragment) -> Unit)? = null
    ) {
        OmniSearch.dismiss()
        val prevScreen = currentScreen
        if (prevScreen == Screen.VAULT && target != Screen.VAULT) {
            lockVaultSession()
        }
        if (prevScreen != Screen.HOME && prevScreen != Screen.BROWSE) {
            cancelFragmentWork(fm.findFragmentByTag(TAG_SECONDARY))
        }
        activity.clearSelectionBeforeScreenSwitch()
        activity.chrome.closeTopSearch(notifyFragment = false)

        currentScreen = target
        activity.chrome.setRawScreenTitle(title)

        val ft = fm.beginTransaction()
        fm.findFragmentByTag(TAG_SECONDARY)?.let { ft.remove(it) }

        val targetFragment: Fragment = if (target == Screen.HOME) {
            val h = getOrCreateHome()
            browseFragment?.takeIf { it.isAdded && !it.isHidden }?.let { ft.hide(it) }
            if (!h.isAdded) {
                ft.add(R.id.fragment_container, h, TAG_HOME)
            } else if (h.isHidden) {
                ft.show(h)
            }
            h
        } else {
            val b = getOrCreateBrowse()
            prepareBrowse?.invoke(b)
            homeFragment?.takeIf { it.isAdded && !it.isHidden }?.let { ft.hide(it) }
            if (!b.isAdded) {
                ft.add(R.id.fragment_container, b, TAG_BROWSE)
            } else if (b.isHidden) {
                ft.show(b)
            }
            b
        }

        commitTransaction(ft)
        if (prevScreen != target) {
            resetViewTransform(targetFragment.view)
        }

        activity.chrome.syncDrawerChecked()
        activity.chrome.syncChrome()
        if ((prevScreen == Screen.ANALYZER) != (target == Screen.ANALYZER)) {
            activity.chrome.requestRootInsets()
        }
    }

    private fun showSecondaryScreen(fragment: Fragment, screen: Screen, title: String) {
        OmniSearch.dismiss()
        val prevScreen = currentScreen
        if (prevScreen == Screen.VAULT && screen != Screen.VAULT) {
            lockVaultSession()
        }
        cancelFragmentWork(fm.findFragmentByTag(TAG_SECONDARY))
        activity.clearSelectionBeforeScreenSwitch()
        activity.chrome.closeTopSearch(notifyFragment = false)

        currentScreen = screen
        activity.chrome.setRawScreenTitle(title)

        val ft = fm.beginTransaction()
        homeFragment?.takeIf { it.isAdded && !it.isHidden }?.let { ft.hide(it) }
        browseFragment?.takeIf { it.isAdded && !it.isHidden }?.let { ft.hide(it) }
        fm.findFragmentByTag(TAG_SECONDARY)?.let { ft.remove(it) }
        ft.add(R.id.fragment_container, fragment, TAG_SECONDARY)

        commitTransaction(ft)
        resetViewTransform(fragment.view)

        activity.chrome.syncDrawerChecked()
        activity.chrome.syncChrome()
        if ((prevScreen == Screen.ANALYZER) != (screen == Screen.ANALYZER)) {
            activity.chrome.requestRootInsets()
        }
    }

    fun homeTitle(): String =
        if (activity.isPickerMode) {
            activity.getString(
                if (activity.pickerAllowMultiple) R.string.picker_title_multiple
                else R.string.picker_title_single
            )
        } else {
            activity.getString(R.string.app_name)
        }

    fun goToHome() {
        archiveReturnCategory = null
        val targetTitle = homeTitle()
        if (currentScreen == Screen.HOME && currentFragment() is HomeFragment) {
            activity.endSelection()
            activity.setScreenTitle(targetTitle)
            (currentFragment() as? HomeFragment)?.refresh()
            activity.chrome.syncChrome()
            return
        }
        showPrimaryScreen(Screen.HOME, targetTitle)
    }

    fun goToBrowse(resetToRoot: Boolean = true) {
        archiveReturnCategory = null
        if (activity.chrome.isDrawerOpen()) {
            activity.chrome.closeDrawer()
        }
        OmniSearch.dismiss()
        if (activity.hasActiveSelection()) {
            activity.endSelection()
        }
        if (resetToRoot) {
            activity.browseDir = FileUtils.internalRoot()
        }
        val title = if (activity.browseDir.absolutePath == FileUtils.internalRoot().absolutePath) {
            activity.getString(R.string.nav_browse)
        } else {
            activity.browseDir.name.ifEmpty { activity.getString(R.string.nav_browse) }
        }
        if (currentScreen == Screen.BROWSE) {
            val b = getOrCreateBrowse()
            if (resetToRoot) {
                b.resetToStorageRoot()
            } else {
                b.showFolder(resetToRoot = false)
            }
            activity.setScreenTitle(title)
            activity.chrome.syncDrawerChecked()
            activity.chrome.syncChrome()
            return
        }
        showPrimaryScreen(Screen.BROWSE, title) { frag ->
            if (resetToRoot) {
                frag.resetToStorageRoot()
            } else {
                frag.showFolder(resetToRoot = false)
            }
        }
    }

    fun openCategory(category: Category) {
        archiveReturnCategory = null
        categoryReturnToAnalyzer = (currentScreen == Screen.ANALYZER)
        val frag = BrowseFragment.forCategory(category)
        showSecondaryScreen(frag, Screen.CATEGORY_VIEW, Repo.categoryTitle(category))
    }

    fun openPathInBrowser(path: String) {
        archiveReturnCategory = null
        if (activity.blocksBrowserPath(path)) {
            activity.showSnackbar(activity.getString(R.string.msg_not_a_folder_you_can_browse))
            return
        }
        val file = File(path)
        if (FileOps.isNativeTrashName(file.name)) {
            val parent = file.parentFile
            if (parent != null && parent.isDirectory) {
                activity.browseDir = parent
                val title = if (parent.absolutePath == FileUtils.internalRoot().absolutePath) {
                    activity.getString(R.string.nav_browse)
                } else {
                    parent.name.ifEmpty { activity.getString(R.string.nav_browse) }
                }
                showPrimaryScreen(Screen.BROWSE, title) { frag ->
                    frag.setDirectory(parent)
                }
                return
            }
        }
        val dir = when {
            file.isDirectory -> file
            file.exists() -> file.parentFile ?: FileUtils.internalRoot()
            else -> {
                activity.showSnackbar(activity.getString(R.string.msg_not_a_folder_you_can_browse))
                return
            }
        }
        activity.browseDir = dir
        val title = if (dir.absolutePath == FileUtils.internalRoot().absolutePath) {
            activity.getString(R.string.nav_browse)
        } else {
            dir.name.ifEmpty { activity.getString(R.string.nav_browse) }
        }
        showPrimaryScreen(Screen.BROWSE, title) { frag ->
            frag.setDirectory(dir)
        }
    }

    fun openArchiveInBrowser(archiveFile: File, preloadedSummary: Archives.Summary? = null) {
        if (!archiveFile.exists()) {
            activity.showSnackbar(activity.getString(R.string.viewer_archive_broken_title))
            return
        }
        archiveReturnToAnalyzer = (currentScreen == Screen.ANALYZER)
        archiveReturnCategory = if (currentScreen == Screen.CATEGORY_VIEW) {
            (currentFragment() as? BrowseFragment)?.activeCategoryOrAlbumOrigin()
        } else {
            null
        }
        archiveFile.parentFile?.takeIf { !activity.blocksBrowserPath(it.absolutePath) }?.let {
            activity.browseDir = it
        }
        showPrimaryScreen(Screen.BROWSE, archiveFile.name) { frag ->
            frag.openArchive(archiveFile, preloadedSummary)
        }
    }

    fun ensureBrowseVisibleForClipboard() {
        val fb = folderBrowse()
        if (currentScreen == Screen.ANALYZER ||
            currentScreen == Screen.TRASH ||
            currentScreen == Screen.SETTINGS ||
            currentScreen == Screen.VAULT ||
            currentScreen == Screen.REMOTE ||
            currentScreen == Screen.APPS ||
            (currentScreen == Screen.BROWSE && fb?.isShowingCategoryOrAlbum() == true)
        ) {
            goToBrowse(resetToRoot = false)
        } else {
            activity.chrome.syncChrome()
        }
    }

    fun goToVault() {
        if (currentScreen == Screen.VAULT && currentFragment() is VaultFragment) {
            (currentFragment() as? VaultFragment)?.refresh()
            return
        }
        BiometricAuth.authenticate(
            activity = activity,
            title = activity.getString(R.string.vault_auth_title),
            subtitle = activity.getString(R.string.vault_auth_subtitle),
            allowSessionGrace = false,
            onSuccess = {
                showSecondaryScreen(
                    VaultFragment(),
                    Screen.VAULT,
                    activity.getString(R.string.nav_vault)
                )
            }
        )
    }

    fun goToApps() {
        if (currentScreen == Screen.APPS && currentFragment() is AppsFragment) {
            (currentFragment() as? AppsFragment)?.refresh()
            return
        }
        showSecondaryScreen(
            AppsFragment(),
            Screen.APPS,
            activity.getString(R.string.nav_apps)
        )
    }

    fun goToRemote() {
        if (currentScreen == Screen.REMOTE && currentFragment() is RemoteFragment) {
            (currentFragment() as? RemoteFragment)?.refresh()
            return
        }
        showSecondaryScreen(
            RemoteFragment(),
            Screen.REMOTE,
            activity.getString(R.string.nav_remote)
        )
    }

    fun exitArchiveIfShowing(archiveFile: File) {
        if (currentScreen == Screen.ANALYZER) {
            (currentFragment() as? AnalyzerFragment)?.onExternalFilesChanged()
        }
        val fb = browseFragment ?: fm.findFragmentByTag(TAG_BROWSE) as? BrowseFragment
        if (fb != null && fb.currentArchiveFile()?.absolutePath == archiveFile.absolutePath) {
            fb.closeArchiveView()
            activity.chrome.syncChrome()
        }
    }

    fun goToTrash() {
        if (currentScreen == Screen.TRASH && currentFragment() is TrashFragment) {
            activity.endSelection()
            (currentFragment() as? TrashFragment)?.refresh()
            return
        }
        showSecondaryScreen(TrashFragment(), Screen.TRASH, activity.getString(R.string.nav_trash))
    }

    fun goToSettings() {
        if (currentScreen == Screen.SETTINGS && currentFragment() is SettingsFragment) return
        showSecondaryScreen(SettingsFragment(), Screen.SETTINGS, activity.getString(R.string.settings_title))
    }

    fun goToAnalyzer(initialMode: String = "overview") {
        val existing = currentFragment() as? AnalyzerFragment
        if (currentScreen == Screen.ANALYZER && existing != null) {
            existing.setMode(initialMode)
            return
        }
        val frag = AnalyzerFragment().also { it.setMode(initialMode) }
        showSecondaryScreen(frag, Screen.ANALYZER, activity.getString(R.string.analyzer_title))
    }

    private fun parentWithinStorageRoot(dir: File): File? {
        val roots = FileUtils.storageRoots().map { it.path }
        val currentPath = dir.absolutePath
        val matchingRoot = roots.firstOrNull { root ->
            currentPath == root || currentPath.startsWith("$root/")
        } ?: FileUtils.internalRoot().absolutePath
        if (currentPath == matchingRoot) return null
        val parent = dir.parentFile ?: return null
        if (!parent.absolutePath.startsWith(matchingRoot)) return null
        if (activity.blocksBrowserPath(parent.absolutePath)) return null
        return parent
    }

    companion object {
        const val TAG_HOME = "screen_home"
        const val TAG_BROWSE = "screen_browse"
        const val TAG_SECONDARY = "screen_secondary"
        private const val KEY_SCREEN = "main_screen"
        private const val KEY_BROWSE_DIR = "main_browse_dir"
        private const val KEY_SCREEN_TITLE = "main_screen_title"
        private const val KEY_EXTERNAL_CLOSE_ON_BACK = "main_ext_close_on_back"
        private const val KEY_ARCHIVE_RETURN_CATEGORY = "main_archive_ret_cat"
    }
}

