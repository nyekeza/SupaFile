package com.supafile.app.ui

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.SupaBeamPull
import com.supafile.app.engine.SupaBeamRadar
import com.supafile.app.engine.WifiTransferServer
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.model.StorageRoot
import com.supafile.app.util.Notify
import com.supafile.app.util.QrBitmap
import java.io.File

/**
 * State controller & radio-permission coordinator for the compact single-screen **SupaBeam** sheet.
 * Delegates view construction to [SupaBeamSheetViews] and remote storage browsing to [SupaBeamRemoteSheet].
 */
object WifiTransferSheet {

    const val EXTRA_BEAM_FILE_PATH = "com.supafile.app.EXTRA_BEAM_FILE_PATH"

    private const val POLL_FAST_MS = 150L
    private const val POLL_IDLE_MS = 2_000L
    private const val NEARBY_SCAN_WINDOW_MS = 15_000L

    private const val WIFI_PURPOSE_NONE = 0
    private const val WIFI_PURPOSE_HOTSPOT = 1
    private const val WIFI_PURPOSE_SCAN = 2

    @Volatile var isForegroundHostActive: Boolean = false
    @Volatile private var sheetCurrentlyOpen: Boolean = false
    private var lastAutoOpenedAuthId: String? = null

    fun isSheetOpen(): Boolean = sheetCurrentlyOpen

    fun launchFromViewer(activity: Activity, item: FileItem) {
        val f = File(item.path)
        if (!f.exists()) return
        activity.startActivity(
            Intent(activity, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_BEAM_FILE_PATH, f.absolutePath)
            }
        )
    }

    private fun isLocationEnabled(context: Context): Boolean = runCatching {
        (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.isLocationEnabled ?: true
    }.getOrDefault(true)

    fun chooseReceiveDestination(activity: MainActivity, onPicked: (File) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val internalRoot = FileUtils.internalRoot()
        val defaultDrop = WifiTransferServer.supaBeamDropDir()
        val vols = FileUtils.refreshStorageVolumes(activity)
        val options = ArrayList<Pair<String, File>>(4)
        val addedPaths = HashSet<String>(4)

        fun addDest(label: String, dir: File) {
            val norm = dir.absolutePath.trimEnd('/')
            if (addedPaths.add(norm)) options.add(label to dir)
        }

        val freeWord = activity.getString(R.string.storage_free)
        val intFree = FileUtils.formatSize(FileUtils.storageStats(internalRoot).freeBytes)
        addDest(activity.getString(R.string.beam_internal_free, "$intFree $freeWord"), defaultDrop)

        for (vol in vols) {
            if (!vol.isRemovable) continue
            val volDir = File(vol.path)
            if (!volDir.isDirectory || !volDir.canWrite()) continue
            val extName = vol.label.takeIf { it.isNotBlank() && it != "SD / USB drive" }
                ?.let { activity.getString(R.string.beam_external_label, it) }
                ?: activity.getString(R.string.beam_external_storage)
            val extFree = FileUtils.formatSize(FileUtils.storageStats(volDir).freeBytes)
            addDest("$extName · $extFree $freeWord", File(volDir, "SupaBeam"))
        }

        val rootPaths = vols.map { it.path.trimEnd('/') }.toHashSet().apply {
            add(internalRoot.absolutePath.trimEnd('/'))
        }
        activity.activeBrowseFolder()
            ?.takeIf { it.isDirectory && it.canWrite() && !rootPaths.contains(it.absolutePath.trimEnd('/')) }
            ?.let { cur -> addDest(activity.getString(R.string.beam_current_folder, cur.name), cur) }

        if (options.size <= 1) {
            onPicked(defaultDrop)
            return
        }

        val sp = activity.applicationContext.getSharedPreferences("supabeam_prefs", Context.MODE_PRIVATE)
        val savedPath = sp.getString("recv_dest_path", null)
        val checkedIdx = options.indexOfFirst { it.second.absolutePath == savedPath }
            .let { idx -> if (idx >= 0) idx else if (vols.any { it.isRemovable }) 1 else 0 }

        DialogCard.choose(
            context = activity,
            title = activity.getString(R.string.beam_save_to),
            options = options.map { it.first },
            checked = checkedIdx
        ) { which ->
            val chosen = options[which].second
            sp.edit().putString("recv_dest_path", chosen.absolutePath).apply()
            onPicked(chosen)
        }
    }

    fun checkAndShowIncomingPrompts(activity: MainActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        WifiTransferServer.consumeReadyReceivedNotice()?.let { (cnt, dir) ->
            activity.refreshCurrent()
            val cntLbl = activity.getString(if (cnt == 1) R.string.beam_files_one else R.string.beam_files_many, cnt)
            Notify.show(
                context = activity,
                message = activity.getString(
                    R.string.beam_received_notice,
                    cntLbl,
                    WifiTransferServer.describeLocalSaveDir(activity, dir)
                ),
                actionLabel = activity.getString(R.string.action_open),
                iconRes = R.drawable.ic_supabeam
            ) {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    activity.openPathInBrowser(dir.absolutePath)
                }
            }
        }
        SupaBeamRadarBanner.syncVisibility(activity)
        val req = WifiTransferServer.currentClientAuth
        if (!sheetCurrentlyOpen &&
            req != null &&
            req.state == WifiTransferServer.AuthDecision.PENDING &&
            !activity.canShowSupaBeamRadarBanner() &&
            lastAutoOpenedAuthId != req.id
        ) {
            lastAutoOpenedAuthId = req.id
            show(activity)
        }
    }

    fun show(
        activity: MainActivity,
        initialSelection: List<FileItem>? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9412)
            }
        }

        val wasAlreadyRunning = WifiTransferServer.isRunning()
        val autoEngageOnOpen = !initialSelection.isNullOrEmpty()

        if (!initialSelection.isNullOrEmpty()) {
            WifiTransferServer.setStagedFiles(initialSelection)
            if (wasAlreadyRunning) {
                Notify.show(
                    activity,
                    activity.getString(R.string.beam_now_beaming, WifiTransferServer.describeItems(initialSelection)),
                    iconRes = R.drawable.ic_supabeam
                )
            }
        } else if (!wasAlreadyRunning) {
            WifiTransferServer.setStagedFiles(null)
            WifiTransferServer.switchToFullDrivePosture()
        }

        val sheet = BottomSheetDialog(activity)
        val pulseHandler = Handler(Looper.getMainLooper())
        val v = SupaBeamSheetViews(activity)

        var userQrStepOverride: Int? = null
        var overridePeerBaseline = -1
        var awaitingHotspotPermission = false
        var awaitingWifiPurpose = WIFI_PURPOSE_NONE
        var awaitingWifiPanelShown = false
        var awaitingWifiOpenedAtMs = 0L
        var syncingPowerSwitch = false

        var nearbyScanning = false
        var nearbyScanStartedAtMs = 0L
        var nearbyScanTimedOut = false
        var detectedPeer: SupaBeamRadar.PeerInfo? = null
        var lastPeerProbeAt = 0L
        var peerProbeRunning = false

        var lastRenderedQrPayload: String? = null
        var lastEffectiveStep = 1
        var lastOtgSig = ""
        var lastAnnouncedAuthId: String? = null
        val internalRootDir = FileUtils.internalRoot()
        // Storage volumes rarely change; refresh on show & media broadcasts, not every poll.
        fun refreshRemovableVols() = FileUtils.refreshStorageVolumes(activity)
            .filter { it.isRemovable && File(it.path).isDirectory }
        var cachedRemovableVols = refreshRemovableVols()
        var renderStateFn: (() -> Unit)? = null
        var ensurePollRunningFn: (() -> Unit)? = null

        fun stopManualNearbyScan(timedOut: Boolean = false) {
            if (!nearbyScanning && !timedOut) return
            nearbyScanning = false
            nearbyScanTimedOut = timedOut
            SupaBeamRadar.stopAirRadar()
        }

        val radarListener: (SupaBeamRadar.PeerInfo?) -> Unit = { radarPeer ->
            if (!WifiTransferServer.isRunning() && radarPeer != null) {
                detectedPeer = radarPeer
                stopManualNearbyScan(timedOut = false)
                if (sheet.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                    renderStateFn?.invoke()
                }
            }
        }

        fun scheduleQuickRefresh() {
            ensurePollRunningFn?.invoke()
            pulseHandler.postDelayed({ renderStateFn?.invoke() }, 150L)
            pulseHandler.postDelayed({ renderStateFn?.invoke() }, 400L)
            pulseHandler.postDelayed({ renderStateFn?.invoke() }, 900L)
        }

        fun fallbackToLocalLinkOrError(msg: String?) {
            if (WifiTransferServer.hasConnectedLocalLink() && WifiTransferServer.start(activity)) {
                scheduleQuickRefresh()
            } else if (!msg.isNullOrBlank()) {
                Notify.show(activity, msg, error = true)
            }
            renderStateFn?.invoke()
        }

        fun openWifiEnablePanel(purpose: Int, promptMsg: String) {
            awaitingWifiPurpose = purpose
            awaitingWifiPanelShown = false
            awaitingWifiOpenedAtMs = System.currentTimeMillis()
            ensurePollRunningFn?.invoke()
            renderStateFn?.invoke()
            Notify.show(activity, promptMsg, iconRes = R.drawable.ic_supabeam)
            val openedPanel = runCatching {
                activity.startActivity(Intent(Settings.Panel.ACTION_WIFI))
                true
            }.getOrDefault(false)
            if (!openedPanel) {
                runCatching { activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
            }
        }

        fun engageDirectHotspotNow() {
            stopManualNearbyScan(timedOut = false)
            userQrStepOverride = null
            overridePeerBaseline = -1
            ensurePollRunningFn?.invoke()
            WifiTransferServer.startLocalHotspot(activity) { ok, err ->
                if (ok) {
                    scheduleQuickRefresh()
                    renderStateFn?.invoke()
                } else {
                    fallbackToLocalLinkOrError(err)
                }
            }
            renderStateFn?.invoke()
        }

        fun beginNearbyScanWindow() {
            if (WifiTransferServer.isRunning() || WifiTransferServer.hotspotStarting) return
            detectedPeer = null
            nearbyScanTimedOut = false
            nearbyScanning = true
            nearbyScanStartedAtMs = System.currentTimeMillis()
            lastPeerProbeAt = 0L
            SupaBeamRadar.addRadarListener(activity, radarListener)
            ensurePollRunningFn?.invoke()
            renderStateFn?.invoke()
        }

        fun checkPendingWifiEnable() {
            val purpose = awaitingWifiPurpose
            if (purpose == WIFI_PURPOSE_NONE) return
            if (purpose == WIFI_PURPOSE_HOTSPOT && WifiTransferServer.isSystemHotspotActive(activity)) {
                awaitingWifiPurpose = WIFI_PURPOSE_NONE
                awaitingWifiPanelShown = false
                if (WifiTransferServer.start(activity)) scheduleQuickRefresh()
                renderStateFn?.invoke()
                return
            }
            if (WifiTransferServer.isWifiRadioEnabled(activity) || WifiTransferServer.isWifiRadioEnabling(activity)) {
                awaitingWifiPurpose = WIFI_PURPOSE_NONE
                awaitingWifiPanelShown = false
                if (purpose == WIFI_PURPOSE_HOTSPOT) engageDirectHotspotNow() else beginNearbyScanWindow()
                return
            }
            val sheetFocused = sheet.window?.decorView?.hasWindowFocus() == true
            if (!sheetFocused) {
                awaitingWifiPanelShown = true
            } else if (awaitingWifiPanelShown && System.currentTimeMillis() - awaitingWifiOpenedAtMs > 500L) {
                awaitingWifiPanelShown = false
                pulseHandler.postDelayed({
                    val curPurpose = awaitingWifiPurpose
                    if (curPurpose == WIFI_PURPOSE_NONE) return@postDelayed
                    if (WifiTransferServer.isWifiRadioEnabled(activity) || WifiTransferServer.isWifiRadioEnabling(activity)) {
                        awaitingWifiPurpose = WIFI_PURPOSE_NONE
                        if (curPurpose == WIFI_PURPOSE_HOTSPOT) engageDirectHotspotNow() else beginNearbyScanWindow()
                    } else if (sheet.window?.decorView?.hasWindowFocus() == true) {
                        awaitingWifiPurpose = WIFI_PURPOSE_NONE
                        renderStateFn?.invoke()
                    }
                }, 350L)
            }
        }

        val neededNearbyPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }

        fun requestStartLocalHotspot() {
            if (WifiTransferServer.hotspotStarting) return
            stopManualNearbyScan(timedOut = false)
            if (WifiTransferServer.isSystemHotspotActive(activity)) {
                userQrStepOverride = null
                overridePeerBaseline = -1
                if (WifiTransferServer.start(activity)) scheduleQuickRefresh()
                renderStateFn?.invoke()
                return
            }
            awaitingHotspotPermission = true
            renderStateFn?.invoke()
            activity.requestSinglePermission(neededNearbyPerm) { granted ->
                awaitingHotspotPermission = false
                if (!granted) {
                    fallbackToLocalLinkOrError(activity.getString(R.string.beam_perm_nearby_hotspot))
                    return@requestSinglePermission
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !isLocationEnabled(activity)) {
                    fallbackToLocalLinkOrError(activity.getString(R.string.beam_location_hotspot))
                    return@requestSinglePermission
                }
                if (WifiTransferServer.isSystemHotspotActive(activity)) {
                    if (WifiTransferServer.start(activity)) scheduleQuickRefresh()
                    renderStateFn?.invoke()
                    return@requestSinglePermission
                }
                if (!WifiTransferServer.isWifiRadioEnabled(activity) && !WifiTransferServer.isWifiRadioEnabling(activity)) {
                    openWifiEnablePanel(WIFI_PURPOSE_HOTSPOT, activity.getString(R.string.beam_wifi_start_hotspot))
                    return@requestSinglePermission
                }
                engageDirectHotspotNow()
            }
        }

        fun startManualNearbyScan() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !isLocationEnabled(activity)) {
                Notify.show(activity, activity.getString(R.string.beam_location_scan), iconRes = R.drawable.ic_supabeam)
                runCatching { activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                return
            }
            activity.requestSinglePermission(neededNearbyPerm) { granted ->
                if (!sheet.isShowing || WifiTransferServer.isRunning()) return@requestSinglePermission
                if (!granted || !SupaBeamRadar.hasNearbyWifiPermission(activity)) {
                    Notify.show(activity, activity.getString(R.string.beam_perm_nearby_scan), error = true)
                    renderStateFn?.invoke()
                    return@requestSinglePermission
                }
                if (!WifiTransferServer.isWifiRadioEnabled(activity) && !WifiTransferServer.isWifiRadioEnabling(activity)) {
                    openWifiEnablePanel(WIFI_PURPOSE_SCAN, activity.getString(R.string.beam_wifi_scan))
                    return@requestSinglePermission
                }
                beginNearbyScanWindow()
            }
        }

        val clearStagedAction: () -> Unit = {
            WifiTransferServer.setStagedFiles(null)
            if (WifiTransferServer.posture == WifiTransferServer.Posture.BEAM) {
                WifiTransferServer.switchToFullDrivePosture()
            }
            lastOtgSig = ""
            renderStateFn?.invoke()
        }
        v.btnClearStaged.setOnClickListener { clearStagedAction() }

        v.btnOpenReceived.setOnClickListener {
            val dir = WifiTransferServer.lastReceivedDir ?: return@setOnClickListener
            sheet.dismiss()
            activity.openPathInBrowser(dir.absolutePath)
        }

        v.powerSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingPowerSwitch) return@setOnCheckedChangeListener
            if (checked) {
                userQrStepOverride = null
                overridePeerBaseline = -1
                if (WifiTransferServer.posture == WifiTransferServer.Posture.FOLDER &&
                    WifiTransferServer.folderScopeDir?.isDirectory != true
                ) {
                    WifiTransferServer.switchToFullDrivePosture()
                }
                requestStartLocalHotspot()
            } else {
                awaitingHotspotPermission = false
                awaitingWifiPurpose = WIFI_PURPOSE_NONE
                awaitingWifiPanelShown = false
                userQrStepOverride = null
                overridePeerBaseline = -1
                v.progressBox.visibility = View.GONE
                WifiTransferServer.stop()
                renderStateFn?.invoke()
            }
        }

        v.stepActionBtn.setOnClickListener {
            if (WifiTransferServer.localHotspotCredentials == null) return@setOnClickListener
            val peersNow = WifiTransferServer.hotspotPeerCount() + WifiTransferServer.activeClientCount()
            if (lastEffectiveStep == 1) {
                userQrStepOverride = 2
                overridePeerBaseline = -1
            } else if (peersNow > 0) {
                userQrStepOverride = 1
                overridePeerBaseline = peersNow
            } else {
                userQrStepOverride = null
                overridePeerBaseline = -1
            }
            renderStateFn?.invoke()
        }

        var syncingScopeChips = false
        val scopeChipActions = HashMap<Int, () -> Unit>()
        val scopeChipKeys = HashMap<String, Int>()

        fun rebuildOtgChips(removableVols: List<StorageRoot>) {
            val staged = WifiTransferServer.stagedSourceItems
            val curPosture = WifiTransferServer.posture
            val scopedPath = WifiTransferServer.folderScopeDir?.absolutePath.orEmpty()
            val structSig = buildString {
                append(staged?.size ?: 0)
                for (vol in removableVols) append('|').append(vol.path).append(':').append(vol.label)
            }
            if (structSig != lastOtgSig) {
                lastOtgSig = structSig
                syncingScopeChips = true
                v.otgScopeChips.setOnCheckedStateChangeListener(null)
                v.otgScopeChips.removeAllViews()
                scopeChipActions.clear()
                scopeChipKeys.clear()

                val primaryTint = ColorStateList.valueOf(v.colorPrimary)
                fun addChip(key: String, label: String, onSelect: () -> Unit) {
                    val id = View.generateViewId()
                    scopeChipActions[id] = onSelect
                    scopeChipKeys[key] = id
                    v.otgScopeChips.addView(Chip(activity).apply {
                        this.id = id
                        text = label
                        isCheckable = true
                        isCheckedIconVisible = true
                        setCheckedIconResource(R.drawable.ic_check)
                        checkedIconTint = primaryTint
                        textSize = 12f
                        chipMinHeight = v.dp(32f).toFloat()
                    })
                }

                if (!staged.isNullOrEmpty()) {
                    addChip("beam", activity.getString(R.string.beam_selected_n, staged.size)) {
                        WifiTransferServer.switchToBeamPosture()
                    }
                }
                addChip("internal", activity.getString(R.string.label_internal_storage)) {
                    WifiTransferServer.switchToFullDrivePosture()
                }
                removableVols.forEachIndexed { idx, vol ->
                    val volDir = File(vol.path)
                    val chipLabel = if (removableVols.size == 1) {
                        activity.getString(R.string.beam_external_storage)
                    } else {
                        vol.label.ifBlank { activity.getString(R.string.beam_external_storage_n, idx + 1) }
                    }
                    addChip("ext:${volDir.absolutePath}", chipLabel) {
                        WifiTransferServer.switchToFolderPosture(volDir)
                    }
                }

                v.otgScopeChips.setOnCheckedStateChangeListener { _, ids ->
                    if (syncingScopeChips) return@setOnCheckedStateChangeListener
                    ids.firstOrNull()?.let { scopeChipActions[it]?.invoke() }
                }
                syncingScopeChips = false
            }

            val activeKey = when (curPosture) {
                WifiTransferServer.Posture.BEAM -> if (!staged.isNullOrEmpty()) "beam" else "internal"
                WifiTransferServer.Posture.FOLDER -> "ext:$scopedPath"
                WifiTransferServer.Posture.FULL_DRIVE -> "internal"
            }
            val wantId = scopeChipKeys[activeKey] ?: scopeChipKeys["internal"]
            if (wantId != null && v.otgScopeChips.checkedChipId != wantId) {
                syncingScopeChips = true
                v.otgScopeChips.check(wantId)
                syncingScopeChips = false
            }
        }

        fun bindPeerReceiveCard() {
            if (WifiTransferServer.isRunning() || WifiTransferServer.hotspotStarting) return
            val pullProg = SupaBeamPull.currentProgress
            val peer = detectedPeer
            v.peerReceiveCard.visibility = View.VISIBLE
            when {
                pullProg != null -> {
                    val (t, s) = SupaBeamPull.formatPullSummary(pullProg)
                    v.peerTitleText.text = t
                    v.peerSubText.text = s
                    v.peerActionBtn.visibility = View.VISIBLE
                    v.peerActionBtn.text = activity.getString(android.R.string.cancel)
                    v.peerActionBtn.setOnClickListener { SupaBeamPull.cancel() }
                }
                peer != null -> {
                    v.peerTitleText.text = peer.device
                    v.peerActionBtn.visibility = View.VISIBLE
                    if (peer.mode == "beam") {
                        val cntLbl = activity.getString(if (peer.beamedCount == 1) R.string.beam_items_one else R.string.beam_items_many, peer.beamedCount)
                        val szLbl = if (peer.beamedBytes > 0L) " · ${FileUtils.formatSize(peer.beamedBytes)}" else ""
                        v.peerSubText.text = activity.getString(R.string.beam_ready_receive, cntLbl, szLbl)
                        v.peerActionBtn.text = activity.getString(R.string.beam_receive)
                        v.peerActionBtn.setOnClickListener {
                            chooseReceiveDestination(activity) { destDir ->
                                SupaBeamPull.receiveFromPeer(
                                    activity = activity,
                                    peer = peer,
                                    vpaths = listOf("sel"),
                                    destDir = destDir,
                                    onDone = { savedDir ->
                                        if (savedDir != null && sheet.isShowing) sheet.dismiss()
                                    }
                                )
                            }
                        }
                    } else {
                        v.peerSubText.text = activity.getString(if (peer.viaAirRadar) R.string.beam_beaming_nearby else R.string.beam_beaming_wifi)
                        v.peerActionBtn.text = activity.getString(R.string.beam_browse)
                        v.peerActionBtn.setOnClickListener {
                            SupaBeamRemoteSheet.show(activity, peer) {
                                if (sheet.isShowing) sheet.dismiss()
                            }
                        }
                    }
                }
                nearbyScanning -> {
                    v.peerTitleText.text = activity.getString(R.string.beam_scanning_nearby)
                    v.peerSubText.text = activity.getString(R.string.beam_scan_other_phone_hint)
                    v.peerActionBtn.visibility = View.VISIBLE
                    v.peerActionBtn.text = activity.getString(R.string.beam_stop)
                    v.peerActionBtn.setOnClickListener {
                        stopManualNearbyScan(timedOut = false)
                        bindPeerReceiveCard()
                    }
                }
                else -> {
                    v.peerTitleText.text = activity.getString(R.string.beam_receive_nearby)
                    v.peerSubText.text = if (nearbyScanTimedOut) {
                        activity.getString(R.string.beam_scan_timed_out)
                    } else {
                        activity.getString(R.string.beam_scan_tap_find)
                    }
                    v.peerActionBtn.visibility = View.VISIBLE
                    v.peerActionBtn.text = activity.getString(R.string.beam_find_nearby)
                    v.peerActionBtn.setOnClickListener { startManualNearbyScan() }
                }
            }
        }

        var isRendering = false
        fun renderState() {
            if (isRendering || activity.isFinishing || activity.isDestroyed) return
            isRendering = true
            try {
                if (WifiTransferServer.isRunning() && !WifiTransferServer.hotspotStarting) {
                    if (!WifiTransferServer.isNetworkReady(activity)) {
                        WifiTransferServer.stop()
                    } else if (!WifiTransferServer.isLocalHotspotActive() &&
                        !WifiTransferServer.hasConnectedLocalLink() &&
                        WifiTransferServer.isWifiRadioEnabled(activity) &&
                        SupaBeamRadar.hasNearbyWifiPermission(activity)
                    ) {
                        engageDirectHotspotNow()
                    }
                }
                val active = WifiTransferServer.isRunning()
                val startingHotspot = WifiTransferServer.hotspotStarting ||
                    awaitingHotspotPermission ||
                    awaitingWifiPurpose == WIFI_PURPOSE_HOTSPOT
                val wantChecked = active || startingHotspot
                if (v.powerSwitch.isChecked != wantChecked) {
                    syncingPowerSwitch = true
                    v.powerSwitch.isChecked = wantChecked
                    syncingPowerSwitch = false
                }

                val pendingAuth = SupaBeamUi.pendingAuthOrNull()
                if (active && pendingAuth != null) {
                    v.authBanner.visibility = View.VISIBLE
                    v.authBannerTitle.text = activity.getString(R.string.beam_allow_client, pendingAuth.clientLabel)
                    v.authBannerSub.text = activity.getString(R.string.beam_allow_client_sub, pendingAuth.clientIp)
                    if (pendingAuth.id != lastAnnouncedAuthId) {
                        lastAnnouncedAuthId = pendingAuth.id
                        v.authBanner.announceForAccessibility(
                            activity.getString(R.string.beam_allow_client, pendingAuth.clientLabel)
                        )
                    }
                    v.btnAuthApprove.setOnClickListener {
                        WifiTransferServer.resolveClientAuth(pendingAuth.id, approve = true)
                    }
                    v.btnAuthBlock.setOnClickListener {
                        WifiTransferServer.resolveClientAuth(pendingAuth.id, approve = false)
                    }
                } else {
                    v.authBanner.visibility = View.GONE
                    lastAnnouncedAuthId = null
                }

                v.updateProgressOnly()

                val removableVols = cachedRemovableVols
                if (WifiTransferServer.posture == WifiTransferServer.Posture.FOLDER) {
                    val curFolder = WifiTransferServer.folderScopeDir
                    if (curFolder == null || !curFolder.isDirectory ||
                        (removableVols.isEmpty() && curFolder.absolutePath == internalRootDir.absolutePath)
                    ) {
                        WifiTransferServer.switchToFullDrivePosture()
                    }
                }

                val staged = WifiTransferServer.stagedSourceItems
                val stagedBytes = WifiTransferServer.stagedTotalBytes
                val hasStaged = !staged.isNullOrEmpty()
                val isBeam = WifiTransferServer.posture == WifiTransferServer.Posture.BEAM && hasStaged

                if (hasStaged || removableVols.isNotEmpty()) {
                    v.otgAccessCard.visibility = View.VISIBLE
                    v.btnClearStaged.visibility = if (hasStaged) View.VISIBLE else View.GONE
                    v.otgAccessTitle.text = if (isBeam) {
                        val desc = WifiTransferServer.describeItems(staged!!)
                        val sz = if (stagedBytes > 0L) " · ${FileUtils.formatSize(stagedBytes)}" else ""
                        "${activity.getString(R.string.beam_beaming)} · ${desc.uppercase()}$sz"
                    } else activity.getString(R.string.beam_beaming)
                    rebuildOtgChips(removableVols)
                } else {
                    v.otgAccessCard.visibility = View.GONE
                }

                val recCnt = WifiTransferServer.receivedCount.get()
                val recDir = WifiTransferServer.lastReceivedDir
                if (active && recCnt > 0 && recDir != null) {
                    v.receivedBar.visibility = View.VISIBLE
                    val cntLbl = activity.getString(if (recCnt == 1) R.string.beam_files_one else R.string.beam_files_many, recCnt)
                    v.receivedBarText.text = activity.getString(
                        R.string.beam_received_notice,
                        cntLbl,
                        WifiTransferServer.describeLocalSaveDir(activity, recDir)
                    )
                } else {
                    v.receivedBar.visibility = View.GONE
                }

                if (startingHotspot && (!active ||
                    (WifiTransferServer.localHotspotCredentials == null && !WifiTransferServer.hasConnectedLocalLink()))) {
                    stopManualNearbyScan(timedOut = false)
                    v.statusText.setTextColor(v.colorMuted)
                    v.statusText.setTypeface(null, Typeface.NORMAL)
                    v.statusText.text = if (awaitingWifiPurpose == WIFI_PURPOSE_HOTSPOT) {
                        activity.getString(R.string.beam_status_waiting_wifi_hotspot)
                    } else {
                        activity.getString(R.string.beam_status_starting)
                    }
                    v.startingTitleText.text = if (awaitingWifiPurpose == WIFI_PURPOSE_HOTSPOT) {
                        activity.getString(R.string.beam_waiting_wifi)
                    } else {
                        activity.getString(R.string.beam_starting_hotspot)
                    }
                    detectedPeer = null
                    v.peerReceiveCard.visibility = View.GONE
                    v.connectionCard.visibility = View.VISIBLE
                    v.startingGroup.visibility = View.VISIBLE
                    v.activeConnWrap.visibility = View.GONE
                    lastRenderedQrPayload = null
                    return
                }

                if (!active) {
                    v.statusText.setTextColor(v.colorMuted)
                    v.statusText.setTypeface(null, Typeface.NORMAL)
                    v.statusText.text = if (awaitingWifiPurpose == WIFI_PURPOSE_SCAN) {
                        activity.getString(R.string.beam_status_waiting_wifi_scan)
                    } else {
                        activity.getString(R.string.beam_status_idle)
                    }
                    v.connectionCard.visibility = View.GONE
                    v.startingGroup.visibility = View.GONE
                    v.activeConnWrap.visibility = View.GONE
                    lastRenderedQrPayload = null

                    if (nearbyScanning) {
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - nearbyScanStartedAtMs >= NEARBY_SCAN_WINDOW_MS) {
                            stopManualNearbyScan(timedOut = true)
                        } else if (!peerProbeRunning && nowMs - lastPeerProbeAt >= 2_500L) {
                            peerProbeRunning = true
                            lastPeerProbeAt = nowMs
                            SupaBeamRadar.probePeerAsync(activity) { found ->
                                peerProbeRunning = false
                                if (found != null && nearbyScanning && !WifiTransferServer.isRunning()) {
                                    detectedPeer = found
                                    stopManualNearbyScan(timedOut = false)
                                    if (sheet.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                                        bindPeerReceiveCard()
                                    }
                                }
                            }
                        }
                    }
                    bindPeerReceiveCard()
                    return
                }

                stopManualNearbyScan(timedOut = false)
                v.statusText.setTextColor(v.colorPrimary)
                v.statusText.setTypeface(null, Typeface.BOLD)
                v.statusText.text = activity.getString(R.string.beam_status_active)
                detectedPeer = null
                v.peerReceiveCard.visibility = View.GONE
                v.connectionCard.visibility = View.VISIBLE
                v.startingGroup.visibility = View.GONE
                v.activeConnWrap.visibility = View.VISIBLE

                val creds = WifiTransferServer.localHotspotCredentials
                val url = WifiTransferServer.serverUrl()
                val clients = WifiTransferServer.activeClientCount()
                val apPeers = WifiTransferServer.hotspotPeerCount()

                fun renderQr(payload: String?) {
                    if (payload == null) {
                        v.singleQrImage.visibility = View.GONE
                        lastRenderedQrPayload = null
                        return
                    }
                    v.singleQrImage.visibility = View.VISIBLE
                    if (payload != lastRenderedQrPayload) {
                        QrBitmap.generate(payload, v.dp(156f))?.let {
                            v.singleQrImage.setImageBitmap(it)
                            lastRenderedQrPayload = payload
                        }
                    }
                }

                if (creds != null) {
                    val (ssid, pass) = creds
                    v.apSsidText.text = ssid
                    v.apPassText.text = when {
                        pass.isNullOrBlank() -> activity.getString(R.string.beam_no_password)
                        pass.length == 8 && pass.all { it.isDigit() } ->
                            activity.getString(R.string.beam_hotspot_key, pass.substring(0, 4), pass.substring(4))
                        else -> pass
                    }

                    val totalPeers = clients + apPeers
                    if (userQrStepOverride == 1 && overridePeerBaseline >= 0 && totalPeers > overridePeerBaseline) {
                        userQrStepOverride = null
                        overridePeerBaseline = -1
                    }
                    val peerJoinedHotspot = totalPeers > 0
                    val effectiveStep = when {
                        url == null -> 1
                        userQrStepOverride != null -> userQrStepOverride!!
                        peerJoinedHotspot -> 2
                        else -> 1
                    }

                    if (lastEffectiveStep == 1 && effectiveStep == 2 && userQrStepOverride == null && peerJoinedHotspot) {
                        runCatching { v.singleQrImage.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                    }
                    lastEffectiveStep = effectiveStep

                    if (effectiveStep == 1) {
                        v.stepTitleText.text = activity.getString(R.string.beam_step1_title)
                        v.stepActionBtn.text = activity.getString(R.string.beam_next)
                        v.stepActionBtn.visibility = if (url != null) View.VISIBLE else View.GONE
                        v.apSection.visibility = View.VISIBLE
                        v.urlText.visibility = View.GONE
                        v.stepHintText.visibility = View.VISIBLE
                        v.stepHintText.text = activity.getString(R.string.beam_step1_hint)
                        v.connFooterText.visibility = View.GONE
                    } else {
                        v.stepTitleText.text = activity.getString(R.string.beam_step2_title)
                        v.stepActionBtn.text = activity.getString(R.string.beam_wifi_qr)
                        v.stepActionBtn.visibility = View.VISIBLE
                        v.apSection.visibility = View.GONE
                        v.urlText.visibility = View.VISIBLE
                        v.stepHintText.visibility = View.VISIBLE
                        v.stepHintText.text = activity.getString(R.string.beam_http_security_hint)
                        if (peerJoinedHotspot && userQrStepOverride == null) {
                            v.connFooterText.visibility = View.VISIBLE
                            v.connFooterText.setTextColor(v.colorPrimary)
                            v.connFooterText.text = activity.getString(if (clients > 0) R.string.beam_connected else R.string.beam_wifi_connected_scan)
                        } else {
                            v.connFooterText.visibility = View.GONE
                        }
                    }

                    renderQr(if (effectiveStep == 1) WifiTransferServer.hotspotWifiQrPayload() else url)
                    v.urlText.text = url ?: activity.getString(R.string.beam_assigning_address)
                } else {
                    userQrStepOverride = null
                    overridePeerBaseline = -1
                    lastEffectiveStep = 1
                    v.stepTitleText.text = if (url != null) activity.getString(R.string.beam_access_files) else activity.getString(R.string.beam_waiting_for_link)
                    v.stepActionBtn.visibility = View.GONE
                    v.apSection.visibility = View.GONE
                    v.urlText.visibility = View.VISIBLE
                    renderQr(url)

                    if (url != null) {
                        v.urlText.text = url
                        v.stepHintText.visibility = View.VISIBLE
                        v.stepHintText.text = activity.getString(R.string.beam_http_security_hint)
                        val usingMobileHotspot = WifiTransferServer.isSystemHotspotActive(activity)
                        v.connFooterText.visibility = View.VISIBLE
                        if (usingMobileHotspot) {
                            if (clients > 0) {
                                v.connFooterText.setTextColor(v.colorPrimary)
                                v.connFooterText.text = activity.getString(R.string.beam_using_mobile_hotspot_connected, clients)
                            } else {
                                v.connFooterText.setTextColor(v.colorMuted)
                                v.connFooterText.text = activity.getString(R.string.beam_using_mobile_hotspot_wait)
                            }
                        } else if (clients > 0) {
                            v.connFooterText.setTextColor(v.colorPrimary)
                            v.connFooterText.text = activity.getString(R.string.beam_connected_n, clients)
                        } else {
                            v.connFooterText.setTextColor(v.colorMuted)
                            v.connFooterText.text = activity.getString(R.string.beam_connect_same_wifi)
                        }
                    } else {
                        v.urlText.text = activity.getString(R.string.beam_assigning_address)
                        v.stepHintText.visibility = View.VISIBLE
                        v.stepHintText.text = activity.getString(R.string.beam_waiting_for_link_hint)
                        v.connFooterText.visibility = View.GONE
                    }
                }
            } finally {
                isRendering = false
            }
        }
        renderStateFn = ::renderState

        val netReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                lastPeerProbeAt = 0L
                checkPendingWifiEnable()
                if (WifiTransferServer.isRunning() || awaitingWifiPurpose != WIFI_PURPOSE_NONE || nearbyScanning) {
                    scheduleQuickRefresh()
                }
                renderState()
            }
        }
        val mediaReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                cachedRemovableVols = refreshRemovableVols()
                renderState()
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
        }
        val mediaFilter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme("file")
        }
        var receiverRegistered = false
        var mediaReceiverRegistered = false
        var pollScheduled = false

        val pollTask = object : Runnable {
            override fun run() {
                pollScheduled = false
                if (!sheet.isShowing || activity.isFinishing || activity.isDestroyed) return
                checkPendingWifiEnable()
                if (WifiTransferServer.isRunning() && WifiTransferServer.isLocalHotspotActive()) {
                    WifiTransferServer.pollHotspotPeers()
                }
                renderState()
                val needsPoll = WifiTransferServer.isRunning() ||
                    WifiTransferServer.hotspotStarting ||
                    awaitingWifiPurpose != WIFI_PURPOSE_NONE ||
                    nearbyScanning
                if (!needsPoll) return
                val waitingStep1 = WifiTransferServer.isRunning() &&
                    WifiTransferServer.localHotspotCredentials != null &&
                    WifiTransferServer.hotspotPeerCount() == 0 &&
                    WifiTransferServer.activeClientCount() == 0
                val delay = when {
                    awaitingWifiPurpose != WIFI_PURPOSE_NONE -> POLL_FAST_MS
                    WifiTransferServer.isRunning() && WifiTransferServer.findLanIpv4() == null -> POLL_FAST_MS
                    waitingStep1 || nearbyScanning -> 900L
                    else -> POLL_IDLE_MS
                }
                pollScheduled = true
                pulseHandler.postDelayed(this, delay)
            }
        }
        ensurePollRunningFn = {
            if (!pollScheduled && sheet.isShowing) {
                pollScheduled = true
                pulseHandler.postDelayed(pollTask, POLL_FAST_MS)
            }
        }

        val stateListener: () -> Unit = {
            activity.runOnUiThread {
                if (WifiTransferServer.isRunning() || WifiTransferServer.hotspotStarting) {
                    ensurePollRunningFn?.invoke()
                }
                renderState()
            }
        }
        val progressListener: () -> Unit = { activity.runOnUiThread { v.updateProgressOnly() } }
        val pullListener: () -> Unit = { activity.runOnUiThread { bindPeerReceiveCard() } }
        WifiTransferServer.addStateListener(stateListener)
        WifiTransferServer.addProgressListener(progressListener)
        SupaBeamPull.addProgressListener(pullListener)

        sheet.setOnShowListener {
            sheetCurrentlyOpen = true
            SupaBeamRadarBanner.syncVisibility(activity)
            runCatching {
                ContextCompat.registerReceiver(activity, netReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                receiverRegistered = true
            }
            runCatching {
                ContextCompat.registerReceiver(activity, mediaReceiver, mediaFilter, ContextCompat.RECEIVER_EXPORTED)
                mediaReceiverRegistered = true
            }
            if (autoEngageOnOpen && !WifiTransferServer.isRunning() && !WifiTransferServer.hotspotStarting) {
                requestStartLocalHotspot()
            } else if (WifiTransferServer.isRunning() || WifiTransferServer.hotspotStarting) {
                ensurePollRunningFn?.invoke()
            }
        }
        sheet.setOnDismissListener {
            sheetCurrentlyOpen = false
            pollScheduled = false
            stopManualNearbyScan(timedOut = false)
            SupaBeamRadar.removeRadarListener(radarListener)
            SupaBeamPull.removeProgressListener(pullListener)
            pulseHandler.removeCallbacksAndMessages(null)
            if (receiverRegistered) {
                receiverRegistered = false
                runCatching { activity.unregisterReceiver(netReceiver) }
            }
            if (mediaReceiverRegistered) {
                mediaReceiverRegistered = false
                runCatching { activity.unregisterReceiver(mediaReceiver) }
            }
            WifiTransferServer.removeStateListener(stateListener)
            WifiTransferServer.removeProgressListener(progressListener)
            SupaBeamRadarBanner.syncVisibility(activity)
        }

        renderState()
        sheet.setContentView(v.scroller)
        SheetChrome.clearNavigationBar(v.scroller)
        sheet.show()
    }
}

