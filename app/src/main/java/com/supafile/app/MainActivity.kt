package com.supafile.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.fragment.app.Fragment
import com.supafile.app.engine.Archives
import com.supafile.app.engine.DropBasket
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.ReadingHub
import com.supafile.app.engine.Repo
import com.supafile.app.engine.StorageAnalyzerEngine
import com.supafile.app.engine.SupaBeamService
import com.supafile.app.engine.VaultManager
import com.supafile.app.engine.WifiTransferServer
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.ui.AnalyzerFragment
import com.supafile.app.ui.ApkInstallController
import com.supafile.app.ui.AppsFragment
import com.supafile.app.ui.BrowseFragment
import com.supafile.app.ui.FileActionCoordinator
import com.supafile.app.ui.FilePickerActivity
import com.supafile.app.ui.HomeFragment
import com.supafile.app.ui.ListHost
import com.supafile.app.ui.MainChromeController
import com.supafile.app.ui.MainNavigationController
import com.supafile.app.ui.MainNavigationController.Screen
import com.supafile.app.ui.OmniSearch
import com.supafile.app.ui.QuickView
import com.supafile.app.ui.RemoteFragment
import com.supafile.app.ui.SupaBeamRadarBanner
import com.supafile.app.ui.SystemPickerController
import com.supafile.app.ui.TaskProgressController
import com.supafile.app.ui.VaultFragment
import com.supafile.app.ui.WelcomeActivity
import com.supafile.app.ui.WifiTransferSheet
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.BiometricAuth
import com.supafile.app.util.ExternalOpen
import com.supafile.app.util.NoticeHost
import com.supafile.app.util.Notify
import com.supafile.app.util.PermissionHelper
import com.supafile.app.util.ThemeHelper
import java.io.File

/**
 * Main single-activity shell (and base host for [FilePickerActivity]), coordinating permissions,
 * incoming share/open intents, navigation, selection bars, and file operations.
 */
open class MainActivity : AppCompatActivity(), NoticeHost {

    enum class SelectionOrigin { TAP, ALL, SIMILAR }

    lateinit var prefs: AppPrefs
    var browseDir: File = FileUtils.internalRoot()

    private val mainHandler = Handler(Looper.getMainLooper())

    internal val nav by lazy(LazyThreadSafetyMode.NONE) {
        MainNavigationController(this)
    }
    internal val chrome by lazy(LazyThreadSafetyMode.NONE) {
        MainChromeController(this, mainHandler)
    }
    private val taskController by lazy(LazyThreadSafetyMode.NONE) {
        TaskProgressController(this)
    }
    private val apkController by lazy(LazyThreadSafetyMode.NONE) {
        ApkInstallController(this)
    }
    private val pickerController by lazy(LazyThreadSafetyMode.NONE) {
        SystemPickerController(this)
    }
    private val fileActions by lazy(LazyThreadSafetyMode.NONE) {
        FileActionCoordinator(this)
    }

    val isPickerMode: Boolean get() = pickerController.isPickerMode
    val pickerAllowMultiple: Boolean get() = pickerController.allowMultiple

    private var selectedItems: List<FileItem> = emptyList()
    private var hadStorageAccess: Boolean = false
    private var welcomeLaunchMandatory: Boolean = false
    private var backCallback: OnBackPressedCallback? = null
    private var lastExitBackAtMs: Long = 0L
    private var externalCloseOnBack: Boolean = false
    private var pendingVaultLockOnResume: Boolean = false
    private var volumeReceiverRegistered: Boolean = false
    private var mediaObserverRegistered: Boolean = false
    private var firstResumeDone: Boolean = false

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            AppExecutors.io {
                FileUtils.refreshStorageVolumes(applicationContext)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    updateDrawerStorage()
                    nav.refreshHomeIfCached()
                }
            }
        }
    }

    // "Just Arrived" freshness: refresh Home shortly after new files land while the app is
    // open (downloads, WhatsApp/Telegram media, camera), instead of waiting for app resume.
    // Debounced so a burst of media events causes at most one refresh.
    private val mediaArrivalRefresh = Runnable {
        mediaRefreshScheduled = false
        if (!isFinishing && !isDestroyed) nav.refreshHomeIfCached()
    }

    private var mediaRefreshScheduled = false
    private val mediaObserver: ContentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (isFinishing || isDestroyed) return
            if (!mediaRefreshScheduled) {
                mediaRefreshScheduled = true
                mainHandler.postDelayed(mediaArrivalRefresh, 400L)
            }
        }
    }

    private val indexBuildListener: (Int) -> Unit = { count ->
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                updateDrawerStorage()
                if (count > 0) {
                    nav.homeFragment?.takeIf { it.isAdded }?.refresh()
                    nav.browseFragment?.takeIf { it.isAdded }?.refresh(silent = true)
                    showSnackbar(
                        resources.getQuantityString(R.plurals.msg_index_ready, count, count)
                    )
                }
            }
        }
    }

    private val basketChangeListener: () -> Unit = {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                chrome.syncChrome()
                nav.refreshHomeIfCached()
            }
        }
    }

    private val readingHubListener: () -> Unit = {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                nav.refreshHomeIfCached()
            }
        }
    }

    private val welcomeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val granted = PermissionHelper.hasStorageAccess(this)
        hadStorageAccess = granted
        val mandatory = welcomeLaunchMandatory
        welcomeLaunchMandatory = false
        if (granted) {
            onStorageAccessReady()
            routeFirstRunGoal()
        } else if (mandatory) {
            // First-run gate: backing out of mandatory setup exits the app entirely.
            finishAndRemoveTask()
        } else {
            refreshCurrent()
        }
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        apkController.onUnknownSourcesResult(externalCloseOnBack)
    }

    private var pendingPermissionCallback: ((Boolean) -> Unit)? = null

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val cb = pendingPermissionCallback
        pendingPermissionCallback = null
        cb?.invoke(granted)
    }

    private var pendingInternalPathsCallback: ((List<String>) -> Unit)? = null

    private val internalPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        VaultManager.launchingInternalVaultViewer = false
        val cb = pendingInternalPathsCallback
        pendingInternalPathsCallback = null
        if (res.resultCode == RESULT_OK) {
            val paths = res.data
                ?.getStringArrayListExtra(SystemPickerController.EXTRA_PICKED_PATHS)
                .orEmpty()
            if (paths.isNotEmpty()) cb?.invoke(paths)
        }
    }

    fun startTask(
        title: String,
        iconRes: Int = R.drawable.ic_archive,
        initialDetail: String = "",
        cancellable: Boolean = true,
        indeterminate: Boolean = true
    ): TaskProgressController.Handle =
        taskController.start(title, iconRes, initialDetail, cancellable, indeterminate)

    fun currentBrowseDir(): File = browseDir
    fun activeBrowseFolder(): File? = if (nav.currentScreen == Screen.BROWSE) browseDir else null

    fun openExtractedFolder(dir: File) {
        if (dir.exists() && dir.isDirectory) {
            openPathInBrowser(dir.absolutePath)
        }
    }

    fun pickFilesInternal(keepVaultSession: Boolean = false, onPicked: (List<String>) -> Unit) {
        pendingInternalPathsCallback = onPicked
        if (keepVaultSession) {
            VaultManager.launchingInternalVaultViewer = true
        }
        val intent = Intent(this, FilePickerActivity::class.java).apply {
            action = Intent.ACTION_GET_CONTENT
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            putExtra(SystemPickerController.EXTRA_INTERNAL_PATH_PICKER, true)
        }
        runCatching { internalPickerLauncher.launch(intent) }.onFailure {
            pendingInternalPathsCallback = null
            if (keepVaultSession) {
                VaultManager.launchingInternalVaultViewer = false
            }
        }
    }

    fun pickDocumentsForUpload(onPicked: (List<Uri>) -> Unit) {
        pickFilesInternal { paths ->
            val uris = paths.mapNotNull { p ->
                val f = File(p)
                if (f.isFile) Uri.fromFile(f) else null
            }
            if (uris.isNotEmpty()) onPicked(uris)
        }
    }

    fun canShowSupaBeamRadarBanner(): Boolean =
        !isPickerMode && selectedItems.isEmpty() &&
            nav.currentScreen != Screen.VAULT &&
            !chrome.isTopNoticeVisible()

    fun requestSinglePermission(permission: String, onResult: (Boolean) -> Unit) {
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            onResult(true)
            return
        }
        pendingPermissionCallback = onResult
        runtimePermissionLauncher.launch(permission)
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPrefs(this)
        // 1.4 replaced per-folder/per-category sort memory with one app-wide setting.
        prefs.clearLegacySortMemory()
        ThemeHelper.applyTheme(this, prefs)
        super.onCreate(savedInstanceState)
        ThemeHelper.syncSplashTheme(this, prefs)
        pickerController.initFromIntent(intent)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        ThemeHelper.applySystemBars(this, prefs)

        chrome.bindViews()
        chrome.applyWindowInsets()
        chrome.wireChrome()
        chrome.wireDrawer()
        wireBackNavigation()

        Repo.addBuildListener(indexBuildListener)
        DropBasket.addListener(basketChangeListener)
        ReadingHub.addListener(readingHubListener)
        registerVolumeReceiver()
        registerMediaObserver()

        hadStorageAccess = PermissionHelper.hasStorageAccess(this)
        val hasExternalHostPayload =
            intent?.getBooleanExtra(ExternalOpen.EXTRA_EXTERNAL_CLOSE_ON_BACK, false) == true
        if (!hadStorageAccess && savedInstanceState == null &&
            (isPickerMode || !prefs.welcomeSeen) && !hasExternalHostPayload
        ) {
            showWelcome(mandatory = true)
        }

        if (savedInstanceState != null) {
            externalCloseOnBack = nav.readSavedExternalCloseOnBack(savedInstanceState)
            val restoredTitle = nav.restoreFromSavedState(savedInstanceState)
            chrome.setRawScreenTitle(restoredTitle)
            chrome.syncDrawerChecked()
            chrome.syncChrome()
        } else if (isPickerMode) {
            goToHome()
        } else {
            goToHome()
            handleIncomingIntent(intent)
        }

        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            if (hadStorageAccess) {
                purgeTrash()
                Repo.ensureIndexed(applicationContext)
            }
            if (!isPickerMode) {
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) chrome.ensureDrawerInflated()
                }, 220L)
            }
            mainHandler.postDelayed({
                nav.prewarmBrowseIfNeeded()
            }, 80L)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!isPickerMode) {
            if (VaultManager.launchingInternalVaultViewer) {
                VaultManager.launchingInternalVaultViewer = false
                BiometricAuth.markVerifiedNow()
            } else if (pendingVaultLockOnResume ||
                (nav.currentScreen == Screen.VAULT && !BiometricAuth.hasRecentSession())
            ) {
                pendingVaultLockOnResume = false
                goToHome()
            }
        }
        val nowHasAccess = PermissionHelper.hasStorageAccess(this)
        if (hadStorageAccess != nowHasAccess) {
            contentResolver.notifyChange(
                android.provider.DocumentsContract.buildRootsUri("$packageName.documents"), null
            )
        }
        if (!hadStorageAccess && nowHasAccess) {
            hadStorageAccess = true
            onStorageAccessReady()
        } else {
            hadStorageAccess = nowHasAccess
        }
        if (firstResumeDone) {
            updateDrawerStorage()
        } else {
            firstResumeDone = true
        }
        WifiTransferSheet.isForegroundHostActive = true
        SupaBeamService.dismissAlertsIfForeground(this)
        com.supafile.app.engine.FileTaskService.dismissDoneNotification(this)
        taskController.syncWithActiveService()
        WifiTransferServer.addStateListener(supaBeamApprovalListener)
        WifiTransferSheet.checkAndShowIncomingPrompts(this)
        SupaBeamRadarBanner.onHostResumed(this)
        chrome.syncChrome()
    }

    private val supaBeamApprovalListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                WifiTransferSheet.checkAndShowIncomingPrompts(this)
            }
        }
    }

    override fun onStop() {
        WifiTransferSheet.isForegroundHostActive = false
        SupaBeamRadarBanner.onHostStopped(this)
        WifiTransferServer.removeStateListener(supaBeamApprovalListener)
        super.onStop()
        if (isPickerMode && pickerController.isInternalPathPicker && !isChangingConfigurations && !isFinishing) {
            VaultManager.launchingInternalVaultViewer = false
            nav.lockVaultSession()
            finish()
            return
        }
        if (!isPickerMode && nav.currentScreen == Screen.VAULT) {
            if (isChangingConfigurations) {
                BiometricAuth.markVerifiedNow()
            } else if (!VaultManager.launchingInternalVaultViewer) {
                nav.lockVaultSession()
                if (!supportFragmentManager.isStateSaved) {
                    goToHome()
                } else {
                    pendingVaultLockOnResume = true
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        nav.saveState(outState, chrome.currentScreenTitle(), externalCloseOnBack)
    }

    override fun onDestroy() {
        unregisterVolumeReceiver()
        unregisterMediaObserver()
        Repo.removeBuildListener(indexBuildListener)
        DropBasket.removeListener(basketChangeListener)
        ReadingHub.removeListener(readingHubListener)
        mainHandler.removeCallbacksAndMessages(null)
        OmniSearch.dismiss()
        if (isFinishing) {
            val root = cacheDir
            val appCtx = applicationContext
            val wipeVault = !isPickerMode
            AppExecutors.index {
                Archives.clearPreviewCache(root)
                if (wipeVault) VaultManager.wipeSessionTempFiles(appCtx)
            }
        }
        super.onDestroy()
    }

    private fun registerVolumeReceiver() {
        if (volumeReceiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addDataScheme("file")
            }
            registerReceiver(volumeReceiver, filter)
            volumeReceiverRegistered = true
        }
    }

    private fun registerMediaObserver() {
        if (mediaObserverRegistered) return
        runCatching {
            contentResolver.registerContentObserver(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
                true,
                mediaObserver
            )
            mediaObserverRegistered = true
        }
    }

    private fun unregisterMediaObserver() {
        if (!mediaObserverRegistered) return
        mediaObserverRegistered = false
        mainHandler.removeCallbacks(mediaArrivalRefresh)
        mediaRefreshScheduled = false
        runCatching { contentResolver.unregisterContentObserver(mediaObserver) }
    }

    private fun unregisterVolumeReceiver() {
        if (!volumeReceiverRegistered) return
        volumeReceiverRegistered = false
        runCatching { unregisterReceiver(volumeReceiver) }
    }

    private fun onStorageAccessReady() {
        purgeTrash()
        Repo.ensureIndexed(applicationContext)
        updateDrawerStorage()
        refreshCurrent()
    }

    /** First-run guided jump into the destination the user picked on the welcome screen. */
    private fun routeFirstRunGoal() {
        if (isFinishing || isDestroyed || isPickerMode) return
        val goal = prefs.firstRunGoal
        prefs.firstRunGoal = ""
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            when (goal) {
                "analyzer" -> goToAnalyzer()
                "beam" -> openWifiTransfer()
                else -> goToHome() // "browse" or unlocked
            }
        }
    }

    fun showWelcome(mandatory: Boolean = false) {
        welcomeLaunchMandatory = mandatory
        welcomeLauncher.launch(
            Intent(this, WelcomeActivity::class.java).apply {
                putExtra(WelcomeActivity.EXTRA_MANDATORY, mandatory)
            }
        )
    }

    private fun wireBackNavigation() {
        val cb = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (stepBack()) {
                    lastExitBackAtMs = 0L
                    syncBackCallback()
                    return
                }
                if (externalCloseOnBack) {
                    closeExternalSession()
                    return
                }
                if (isPickerMode) {
                    setResult(RESULT_CANCELED)
                    finish()
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastExitBackAtMs <= 2200L) {
                    finish()
                    return
                }
                lastExitBackAtMs = now
                showSnackbar(getString(R.string.msg_press_back_to_exit))
            }
        }
        backCallback = cb
        onBackPressedDispatcher.addCallback(this, cb)
        syncBackCallback()
    }

    internal fun syncBackCallback() {
        backCallback?.isEnabled = true
    }

    internal fun stepBack(): Boolean = nav.stepBack(externalCloseOnBack)

    // =========================================================================
    // Navigation & Chrome delegation (preserving public & internal API)
    // =========================================================================

    internal fun currentFragment(): Fragment? = nav.currentFragment()
    internal fun folderBrowse(): BrowseFragment? = nav.folderBrowse()
    internal fun hasActiveSelection(): Boolean = selectedItems.isNotEmpty()
    fun isActiveBrowser(frag: BrowseFragment): Boolean = nav.isActiveBrowser(frag)

    fun goToHome() = nav.goToHome()
    fun goToBrowse(resetToRoot: Boolean = true) = nav.goToBrowse(resetToRoot)
    fun openCategory(category: Category) = nav.openCategory(category)
    fun openPathInBrowser(path: String) = nav.openPathInBrowser(path)
    fun openArchiveInBrowser(archiveFile: File, preloadedSummary: Archives.Summary? = null) =
        nav.openArchiveInBrowser(archiveFile, preloadedSummary)
    fun ensureBrowseVisibleForClipboard() = nav.ensureBrowseVisibleForClipboard()
    fun openWifiTransfer() = WifiTransferSheet.show(this)
    fun goToVault() = nav.goToVault()
    fun goToApps() = nav.goToApps()
    fun goToRemote() = nav.goToRemote()
    fun exitArchiveIfShowing(archiveFile: File) = nav.exitArchiveIfShowing(archiveFile)
    fun goToTrash() = nav.goToTrash()
    fun goToSettings() = nav.goToSettings()
    fun goToAnalyzer(initialMode: String = "overview") = nav.goToAnalyzer(initialMode)

    fun setScreenTitle(title: String) = chrome.setScreenTitle(title)

    fun setAnalyzerHeader(
        title: String,
        subtitle: String? = null,
        truncateStart: Boolean = false,
        showSelectButton: Boolean = false,
        hasSelection: Boolean = false
    ) = chrome.setAnalyzerHeader(title, subtitle, truncateStart, showSelectButton, hasSelection)

    fun syncBrowseChrome() = chrome.syncChrome()
    fun onContentScrolled(dy: Int, atTop: Boolean = false, atBottom: Boolean = false) =
        chrome.onContentScrolled(dy = dy, atTop = atTop, atBottom = atBottom)
    fun updateDrawerStorage() = chrome.updateDrawerStorage()

    fun notifyLockedFolderRestricted(name: String) {
        Notify.show(
            context = this,
            message = getString(R.string.msg_locked_folder_restricted, name),
            error = true,
            topCentered = true,
            iconRes = R.drawable.ic_visibility_off
        )
    }

    fun notifyFolderLockState(message: String) {
        Notify.show(
            context = this,
            message = message,
            error = false,
            topCentered = true,
            iconRes = R.drawable.ic_visibility_off
        )
    }

    // =========================================================================
    // Selection state
    // =========================================================================

    internal fun currentSelection(): List<FileItem> {
        val fromHost = (currentFragment() as? ListHost)?.selectedItems()
        return if (!fromHost.isNullOrEmpty()) fromHost else selectedItems
    }

    internal fun clearSelectionBeforeScreenSwitch() {
        if (selectedItems.isNotEmpty()) {
            (currentFragment() as? ListHost)?.clearSelection()
            selectedItems = emptyList()
            chrome.applySelectionChrome(emptyList(), SelectionOrigin.TAP)
        }
    }

    fun updateSelection(items: List<FileItem>, origin: SelectionOrigin = SelectionOrigin.TAP) {
        if (items.isNotEmpty()) chrome.blurTopSearchIfNeeded()
        selectedItems = items
        chrome.applySelectionChrome(items, origin)
        chrome.syncChrome()
    }

    fun endSelection() {
        selectedItems = emptyList()
        (currentFragment() as? ListHost)?.clearSelection()
        OmniSearch.clearSelectionIfOpen()
        chrome.applySelectionChrome(emptyList(), SelectionOrigin.TAP)
        chrome.syncChrome()
    }

    // =========================================================================
    // Unified top-centered NoticeHost (chip_notice.xml)
    // =========================================================================

    fun showSnackbar(
        message: String,
        actionLabel: String? = null,
        action: (() -> Unit)? = null
    ) {
        Notify.show(
            context = this,
            message = message,
            actionLabel = actionLabel,
            error = false,
            topCentered = true,
            action = action
        )
    }

    override fun showNotice(
        message: String,
        actionLabel: String?,
        error: Boolean,
        @Suppress("UNUSED_PARAMETER") topCentered: Boolean,
        iconRes: Int,
        action: (() -> Unit)?
    ) = chrome.showNotice(message, actionLabel, error, iconRes, action)

    // =========================================================================
    // FAB, clipboard & file actions
    // =========================================================================

    fun notifyClipboardChanged() {
        nav.browseFragment?.onClipboardChanged()
        (currentFragment() as? BrowseFragment)?.takeIf { it !== nav.browseFragment }
            ?.onClipboardChanged()
        if (nav.currentScreen == Screen.HOME) {
            nav.refreshHomeIfCached()
        }
        chrome.syncChrome()
    }

    internal fun resolveClipboardTarget(): Pair<Boolean, File> {
        val fb = folderBrowse()
        val targetDir = if (nav.currentScreen == Screen.BROWSE && fb != null &&
            !fb.isShowingArchive() && !fb.isShowingCategoryOrAlbum()
        ) {
            return true to fb.currentDirectory().also { browseDir = it }
        } else {
            browseDir
        }
        return false to targetDir
    }

    internal fun refreshHomeIfCached() = nav.refreshHomeIfCached()

    internal fun onFabMainClicked() {
        if (nav.currentScreen == Screen.VAULT) {
            (currentFragment() as? VaultFragment)?.openPlusSheet()
            return
        }
        val fb = folderBrowse()
        if (nav.currentScreen == Screen.BROWSE && fb != null && fb.isShowingArchive()) {
            if (selectedItems.isNotEmpty()) {
                fb.extractSelectedArchiveItems()
            } else {
                fb.promptExtractCurrentArchive()
            }
        }
    }

    fun onFileClicked(item: FileItem, siblings: List<FileItem>? = null) {
        if (item.isDirectory) {
            openPathInBrowser(item.path)
            return
        }
        ReadingHub.recordRecent(this, item.path)
        val file = File(item.path)
        if (!file.exists()) {
            Repo.invalidateMemoryCaches()
            val appCtx = applicationContext
            AppExecutors.io {
                Repo.forget(appCtx, item.path)
            }
            refreshCurrent()
            return
        }
        if (isPickerMode) {
            if (!pickerMatchesMime(item)) {
                notifyPickerMimeMismatch()
                return
            }
            confirmPickerSelection(listOf(item))
            return
        }
        if (!QuickView.openOrExternal(this, item, siblings = siblings)) {
            Notify.show(this, getString(R.string.msg_no_app_can_open_this_file), error = true)
        }
    }

    fun moveSelectionToVault(items: List<FileItem>) = fileActions.moveSelectionToVault(items)
    internal fun beamSelection(items: List<FileItem>) = fileActions.beamSelection(items)
    internal fun shareSelection(items: List<FileItem>) = fileActions.shareSelection(items)
    fun stageClipboard(items: List<FileItem>, isCut: Boolean) = fileActions.stageClipboard(items, isCut)
    internal fun deleteItems(items: List<FileItem>, permanent: Boolean) = fileActions.deleteItems(items, permanent)
    internal fun restoreItemsFromTrash(items: List<FileItem>) = fileActions.restoreItemsFromTrash(items)
    fun restoreAllFromTrash(entries: List<FileOps.Trashed>) = fileActions.restoreAllFromTrash(entries)
    fun confirmEmptyTrash(count: Int, bytes: Long) = fileActions.confirmEmptyTrash(count, bytes)
    fun purgeTrash() = fileActions.purgeTrash()
    fun pasteHere(destOverride: File? = null) = fileActions.pasteHere(destOverride)
    internal fun extractArchives(items: List<FileItem>) = fileActions.extractArchives(items)

    // =========================================================================
    // Storage, rename sync & picker/installer delegation
    // =========================================================================

    fun blocksBrowserPath(path: String): Boolean {
        val trashRoots = setOf(
            File(FileUtils.internalRoot(), FileOps.SHARED_TRASH_NAME).absolutePath,
            File(FileUtils.internalRoot(), FileOps.LEGACY_TRASH_NAME).absolutePath
        )
        if (path in trashRoots) return true
        val blockedRoots = buildList {
            add(filesDir.absolutePath)
            add(cacheDir.absolutePath)
            add(noBackupFilesDir.absolutePath)
            getExternalFilesDir(null)?.absolutePath?.let { add(it) }
        }
        return blockedRoots.any { root -> path == root || path.startsWith("$root/") }
    }

    fun onPathsRenamed(renames: List<Pair<String, String>>) {
        if (renames.isEmpty()) return
        prefs.relocateAllPaths(renames)
        val mappedBrowse = FileUtils.relocatePath(browseDir.absolutePath, renames)
        if (mappedBrowse != browseDir.absolutePath) {
            browseDir = File(mappedBrowse)
        }
        OmniSearch.onPathsRenamed(renames)
        endSelection()
        Repo.applyRenames(applicationContext, renames)
        for (frag in supportFragmentManager.fragments) {
            if (!frag.isAdded) continue
            when (frag) {
                is BrowseFragment -> frag.onPathsRenamed(renames)
                is HomeFragment -> frag.refresh()
                is AnalyzerFragment -> frag.onPathsRenamed(renames)
            }
        }
        chrome.syncChrome()
    }

    fun refreshCurrent() {
        BrowseFragment.invalidateDirSnapshots()
        val current = currentFragment()
        when (current) {
            is ListHost -> current.refresh()
            is HomeFragment -> current.refresh()
            is AnalyzerFragment -> current.onExternalFilesChanged()
            is AppsFragment -> current.refresh()
            is RemoteFragment -> current.refresh()
        }
        nav.refreshBackgroundPrimaryFragments(current)
        updateDrawerStorage()
        chrome.syncChrome()
    }

    fun syncIndex() {
        val dir = browseDir
        val ctx = applicationContext
        StorageAnalyzerEngine.invalidateCache()
        AppExecutors.index { Repo.indexDirectory(ctx, dir) }
    }

    fun canInstallPackages(): Boolean = apkController.canInstallPackages()

    fun installApkFile(apkFile: File, externalCloseOnBack: Boolean = false) =
        apkController.installApkFile(apkFile, unknownSourcesLauncher, externalCloseOnBack)

    fun hasStrictPickerMimeFilter(): Boolean = pickerController.hasStrictMimeFilter()
    fun pickerMatchesMime(item: FileItem): Boolean = pickerController.matchesMime(item)
    fun pickerCategoryMayMatch(category: Category): Boolean = pickerController.categoryMayMatch(category)
    fun pickerMimeSummaryLabel(): String = pickerController.mimeSummaryLabel()
    internal fun pickerTopSubtitle(onHome: Boolean): String? = pickerController.topSubtitle(onHome)
    fun notifyPickerMimeMismatch() = pickerController.notifyMimeMismatch()
    fun confirmPickerSelection(items: List<FileItem>) = pickerController.confirmSelection(items)

    // =========================================================================
    // External session & incoming SEND / VIEW intents
    // =========================================================================

    internal fun isExternalCloseOnBack(): Boolean = externalCloseOnBack

    fun clearExternalCloseOnBack() {
        if (!externalCloseOnBack) return
        externalCloseOnBack = false
        chrome.syncChrome()
        syncBackCallback()
    }

    fun closeExternalSession() {
        externalCloseOnBack = false
        if (isTaskRoot) {
            finishAndRemoveTask()
        } else {
            moveTaskToBack(true)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val isVaultTarget = intent.component?.className?.endsWith("SupaVaultShareAlias") == true
            val uris = ExternalOpen.extractUris(intent)
            val intentMime = intent.type
            setIntent(Intent(this, MainActivity::class.java))

            if (uris.isEmpty()) {
                val msg = if (isVaultTarget) getString(R.string.msg_could_not_import_that_file)
                else "Share files to use SupaBeam"
                Notify.show(
                    this,
                    msg,
                    error = isVaultTarget,
                    iconRes = if (isVaultTarget) R.drawable.ic_shield else R.drawable.ic_supabeam
                )
                return
            }
            if (isVaultTarget && !BiometricAuth.ensureDeviceSecured(this)) {
                return
            }
            val appCtx = applicationContext
            AppExecutors.io {
                var batchDir: File? = null
                val staged = ArrayList<FileItem>(uris.size)
                for (u in uris) {
                    val local = ExternalOpen.tryResolveReadableLocalFile(appCtx, u, prefs)
                        ?: ExternalOpen.stageUriToDir(
                            context = appCtx,
                            uri = u,
                            intentMime = if (uris.size == 1) intentMime else null,
                            targetDir = batchDir ?: ExternalOpen.createBatchCacheDir(appCtx).also { batchDir = it },
                            uniqueIfExists = false
                        )
                    if (local != null && local.exists()) staged.add(FileItem.fromFile(local))
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (staged.isNotEmpty()) {
                        if (isVaultTarget) {
                            moveSelectionToVault(staged)
                        } else {
                            WifiTransferSheet.show(this, staged)
                        }
                    } else {
                        Notify.show(this, getString(R.string.msg_could_not_import_that_file), error = true)
                    }
                }
            }
            return
        }
        val beamPath = intent.getStringExtra(WifiTransferSheet.EXTRA_BEAM_FILE_PATH)
        if (!beamPath.isNullOrBlank()) {
            intent.removeExtra(WifiTransferSheet.EXTRA_BEAM_FILE_PATH)
            val f = File(beamPath)
            if (f.exists()) {
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) beamSelection(listOf(FileItem.fromFile(f)))
                }
            }
            return
        }
        if (intent.getBooleanExtra(SupaBeamService.EXTRA_OPEN_SUPABEAM, false)) {
            intent.removeExtra(SupaBeamService.EXTRA_OPEN_SUPABEAM)
            mainHandler.post {
                if (!isFinishing && !isDestroyed) WifiTransferSheet.show(this)
            }
            return
        }
        val shortcut = intent.getStringExtra("shortcut")
        if (!shortcut.isNullOrBlank()) {
            intent.removeExtra("shortcut")
            when (shortcut) {
                "clean" -> goToAnalyzer("overview")
                "browse" -> goToBrowse(resetToRoot = true)
                "beam" -> mainHandler.post {
                    if (!isFinishing && !isDestroyed) WifiTransferSheet.show(this)
                }
                "duplicates" -> goToAnalyzer("duplicates")
            }
            return
        }

        val extPath = intent.getStringExtra(ExternalOpen.EXTRA_EXTERNAL_FILE_PATH)
        if (!extPath.isNullOrBlank()) {
            val closeOnBack = intent.getBooleanExtra(ExternalOpen.EXTRA_EXTERNAL_CLOSE_ON_BACK, false)
            intent.removeExtra(ExternalOpen.EXTRA_EXTERNAL_FILE_PATH)
            intent.removeExtra(ExternalOpen.EXTRA_EXTERNAL_CLOSE_ON_BACK)
            val file = File(extPath)
            if (file.isFile) {
                externalCloseOnBack = closeOnBack
                chrome.syncChrome()
                syncBackCallback()
                val item = FileItem.fromFile(file)
                if (!QuickView.openBuiltIn(this, item, externalSession = closeOnBack)) {
                    if (!FileOps.open(this, item)) {
                        Notify.show(this, getString(R.string.msg_no_app_can_open_this_file), error = true)
                    }
                    if (closeOnBack) closeExternalSession()
                }
            } else if (closeOnBack) {
                closeExternalSession()
            }
        }
    }

    internal fun isArchive(item: FileItem): Boolean =
        !item.isDirectory && Archives.isInspectableArchive(File(item.path))

    internal fun isAlreadyCompressed(item: FileItem): Boolean =
        !item.isDirectory && (
            FileUtils.categoryOf(item) == Category.ARCHIVES ||
                Archives.isBrowsableArchive(File(item.path))
            )
}

