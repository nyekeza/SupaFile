package com.supafile.app.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.graphics.ColorUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.SupaBeamPull
import com.supafile.app.engine.SupaBeamRadar
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Bi-directional Material You Native Remote Storage Browser (`SupaFile <-> SupaFile`):
 *  - Connects directly via [SupaBeamRadar.connectPeerNetworkBlocking] (`WifiNetworkSpecifier`,
 *    preserving `5G`/`LTE` mobile data and auto-restoring home Wi-Fi on dismiss).
 *  - Browse remote folders, search remotely, **Save** selected files/folders at 3-lane Keep-Alive
 *    speed, AND **Send** local files straight into the remote device without disconnecting.
 */
object SupaBeamRemoteSheet {

    private data class RemoteRow(
        val vpath: String,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val kind: String
    )

    private fun parseRemoteRows(arr: JSONArray?): ArrayList<RemoteRow> {
        val rows = ArrayList<RemoteRow>(arr?.length() ?: 0)
        if (arr == null) return rows
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            rows.add(
                RemoteRow(
                    vpath = o.optString("p", ""),
                    name = o.optString("name", ""),
                    isDir = o.optBoolean("isDir", false),
                    size = o.optLong("size", 0L),
                    kind = o.optString("kind", "doc")
                )
            )
        }
        return rows
    }

    fun show(
        activity: MainActivity,
        peer: SupaBeamRadar.PeerInfo,
        onStartedPull: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        SupaBeamRadar.stopAirRadar()

        val mainHandler = Handler(Looper.getMainLooper())
        val d = activity.resources.displayMetrics.density
        fun dp(v: Float) = (v * d).roundToInt()

        val colorSurface = ThemeHelper.resolveColor(activity, "colorSurfaceContainerLow")
        val colorCard = ThemeHelper.resolveColor(activity, "colorSurfaceContainerHigh")
        val colorPrimary = ThemeHelper.resolveColor(activity, "colorPrimary")
        val colorOnPrimary = ThemeHelper.resolveColor(activity, "colorOnPrimary")
        val colorOnSurface = ThemeHelper.resolveColor(activity, "colorOnSurface")
        val colorMuted = ThemeHelper.resolveColor(activity, "colorOnSurfaceVariant")
        val colorError = ThemeHelper.resolveColor(activity, "colorError")

        fun rounded(c: Int, rDp: Float) = GradientDrawable().apply {
            cornerRadius = dp(rDp).toFloat()
            setColor(c)
        }

        val sheet = BottomSheetDialog(activity)
        SupaBeamRadar.browseSessionActive = true

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorSurface)
            setPadding(dp(16f), dp(10f), dp(16f), dp(18f))
        }
        root.addView(View(activity).apply {
            background = rounded(ColorUtils.setAlphaComponent(colorMuted, 75), 4f)
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10f)
            }
        })

        fun roundIconBtn(iconRes: Int, endDp: Float, descRes: Int) = ImageView(activity).apply {
            setImageResource(iconRes)
            setColorFilter(colorOnSurface)
            contentDescription = activity.getString(descRes)
            isFocusable = true
            background = rounded(ColorUtils.setAlphaComponent(colorOnSurface, 18), 99f)
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f)).apply { marginEnd = dp(endDp) }
        }
        fun headerPillBtn(label: String, filled: Boolean) = MaterialButton(activity).apply {
            text = label
            insetTop = 0
            insetBottom = 0
            minHeight = dp(48f)
            minimumHeight = 0
            cornerRadius = dp(11f)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundColor(if (filled) colorPrimary else ColorUtils.setAlphaComponent(colorPrimary, 28))
            setTextColor(if (filled) colorOnPrimary else colorPrimary)
            setPadding(dp(12f), 0, dp(12f), 0)
        }

        val btnBack = roundIconBtn(R.drawable.ic_back, 9f, R.string.action_back).apply { visibility = View.GONE }
        val titleTv = TextView(activity).apply {
            text = peer.device
            setTextColor(colorOnSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnSearchToggle = roundIconBtn(R.drawable.ic_search, 7f, R.string.action_search)
        val btnSend = headerPillBtn(activity.getString(R.string.beam_send), filled = false).apply {
            visibility = if (peer.writable) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(7f) }
        }
        val btnSave = headerPillBtn(activity.getString(R.string.beam_save_all), filled = true).apply { visibility = View.GONE }
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(btnBack)
            addView(titleTv)
            addView(btnSearchToggle)
            addView(btnSend)
            addView(btnSave)
        })

        val searchWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = rounded(colorCard, 12f)
            setPadding(dp(11f), dp(2f), dp(8f), dp(2f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }
        val searchInput = EditText(activity).apply {
            hint = activity.getString(R.string.beam_search_hint, peer.device)
            setHintTextColor(colorMuted)
            setTextColor(colorOnSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = null
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, dp(36f), 1f)
        }
        val btnSearchClose = ImageView(activity).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(colorMuted)
            contentDescription = activity.getString(R.string.action_close)
            isFocusable = true
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f))
        }
        searchWrap.addView(searchInput)
        searchWrap.addView(btnSearchClose)
        root.addView(searchWrap)

        val transferBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = rounded(colorCard, 13f)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }
        val transferTxt = TextView(activity).apply {
            setTextColor(colorOnSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnTransferCancel = TextView(activity).apply {
            text = activity.getString(android.R.string.cancel)
            setTextColor(colorError)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            minimumHeight = dp(48f)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            setPadding(dp(12f), 0, 0, 0)
            setOnClickListener { SupaBeamPull.cancel() }
        }
        val transferBar = LinearProgressIndicator(activity).apply {
            max = 100
            trackCornerRadius = dp(99f)
            trackThickness = dp(4f)
            setIndicatorColor(colorPrimary)
            trackColor = ColorUtils.setAlphaComponent(colorPrimary, 36)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5f) }
        }
        transferBox.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(transferTxt)
            addView(btnTransferCancel)
        })
        transferBox.addView(transferBar)
        root.addView(transferBox)

        val subTv = TextView(activity).apply {
            text = if (peer.viaAirRadar) {
                activity.getString(R.string.beam_connecting_direct, peer.device)
            } else {
                activity.getString(R.string.beam_loading_files)
            }
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnSelectToggle = TextView(activity).apply {
            visibility = View.GONE
            setTextColor(colorPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            minimumHeight = dp(48f)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            setPadding(dp(12f), 0, dp(2f), 0)
        }
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, dp(8f))
            addView(subTv)
            addView(btnSelectToggle)
        })

        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val listScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            background = rounded(colorCard, 18f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.54f).roundToInt()
            )
            addView(listCol)
        }
        root.addView(listScroll)
        sheet.setContentView(root)
        SheetChrome.clearNavigationBar(root)

        var activeHost = peer.host
        var activeTok = peer.token
        var curVpath = ""
        var curWritable = peer.writable
        var curRows: List<RemoteRow> = emptyList()
        var defaultUploadVpath = "vol0/Download/SupaBeam"
        val navStack = ArrayList<String>()
        val selected = LinkedHashSet<String>()
        val rowSyncers = ArrayList<() -> Unit>()
        var searchRun: Runnable? = null

        var backCallback: OnBackPressedCallback? = null

        fun syncHeaderState() {
            val curItemCount = curRows.size
            btnBack.visibility = if (navStack.isNotEmpty()) View.VISIBLE else View.GONE
            backCallback?.isEnabled = searchWrap.visibility == View.VISIBLE ||
                selected.isNotEmpty() ||
                navStack.isNotEmpty()

            if (curItemCount > 0 && curVpath.isNotEmpty()) {
                btnSelectToggle.visibility = View.VISIBLE
                btnSelectToggle.text = activity.getString(if (selected.size == curItemCount) R.string.beam_clear_selection else R.string.action_select_all)
            } else {
                btnSelectToggle.visibility = View.GONE
            }

            if (selected.isNotEmpty()) {
                btnSend.visibility = View.GONE
                btnSave.visibility = View.VISIBLE
                btnSave.text = activity.getString(R.string.beam_save_n, selected.size)
            } else {
                btnSend.visibility = if (curWritable && searchWrap.visibility != View.VISIBLE) View.VISIBLE else View.GONE
                val canSaveFolder = curVpath.contains('/') && curItemCount > 0 && searchWrap.visibility != View.VISIBLE
                btnSave.visibility = if (canSaveFolder) View.VISIBLE else View.GONE
                btnSave.text = activity.getString(R.string.beam_save_all)
            }
        }

        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                when {
                    searchWrap.visibility == View.VISIBLE -> btnSearchClose.performClick()
                    selected.isNotEmpty() -> {
                        selected.clear()
                        rowSyncers.forEach { it() }
                        syncHeaderState()
                    }
                    navStack.isNotEmpty() -> btnBack.performClick()
                    else -> {
                        isEnabled = false
                        sheet.dismiss()
                    }
                }
            }
        }.also { sheet.onBackPressedDispatcher.addCallback(it) }

        btnSelectToggle.setOnClickListener {
            if (curRows.isEmpty()) return@setOnClickListener
            if (selected.size == curRows.size) {
                selected.clear()
            } else {
                for (r in curRows) if (r.vpath.isNotEmpty()) selected.add(r.vpath)
            }
            rowSyncers.forEach { it() }
            syncHeaderState()
        }

        fun renderTransferProgress(prog: SupaBeamPull.PullProgress?) {
            if (!sheet.isShowing || activity.isFinishing || activity.isDestroyed) return
            if (prog == null) {
                transferBox.visibility = View.GONE
                return
            }
            transferBox.visibility = View.VISIBLE
            val (t, s) = SupaBeamPull.formatPullSummary(prog)
            transferTxt.text = "$t · $s"
            transferBar.progress = SupaBeamPull.progressPercent(prog)
        }

        fun iconFor(row: RemoteRow): Int = when {
            row.isDir -> R.drawable.ic_folder
            row.kind == "img" -> R.drawable.ic_file_image
            row.kind == "vid" -> R.drawable.ic_file_video
            row.kind == "aud" -> R.drawable.ic_file_audio
            row.kind == "pdf" -> R.drawable.ic_file_pdf
            row.kind == "apk" -> R.drawable.ic_file_apk
            row.kind == "arc" -> R.drawable.ic_file_zip
            else -> R.drawable.ic_doc
        }

        var loadFolderFn: ((String, Boolean) -> Unit)? = null

        fun renderRows(rows: List<RemoteRow>, headerTitle: String, subtitleHint: String) {
            selected.clear()
            rowSyncers.clear()
            curRows = rows
            titleTv.text = headerTitle
            subTv.text = subtitleHint
            syncHeaderState()
            listCol.removeAllViews()
            if (rows.isEmpty()) {
                listCol.addView(TextView(activity).apply {
                    text = activity.getString(R.string.beam_no_items)
                    setTextColor(colorMuted)
                    gravity = Gravity.CENTER
                    setPadding(dp(16f), dp(36f), dp(16f), dp(36f))
                })
                return
            }
            for (r in rows) {
                val rowView = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56f)
                    isFocusable = true
                    isClickable = true
                    setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                }
                val chk = ImageView(activity).apply {
                    setImageResource(R.drawable.ic_check)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    isClickable = false
                    layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { marginEnd = dp(10f) }
                    setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
                }
                ViewCompat.setAccessibilityDelegate(rowView, object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = android.widget.CheckBox::class.java.name
                        info.isCheckable = true
                        info.isChecked = selected.contains(r.vpath)
                        info.text = r.name
                    }
                })
                val syncRowVisual: () -> Unit = {
                    val on = selected.contains(r.vpath)
                    chk.background = rounded(
                        if (on) colorPrimary else ColorUtils.setAlphaComponent(colorOnSurface, 34),
                        99f
                    )
                    chk.setColorFilter(if (on) colorOnPrimary else 0x00000000)
                    rowView.setBackgroundColor(
                        if (on) ColorUtils.setAlphaComponent(colorPrimary, 26) else 0x00000000
                    )
                }
                rowSyncers.add(syncRowVisual)
                syncRowVisual()
                val ico = ImageView(activity).apply {
                    setImageResource(iconFor(r))
                    setColorFilter(if (r.isDir) colorPrimary else colorMuted)
                    layoutParams = LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { marginEnd = dp(10f) }
                }
                val txtCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(TextView(activity).apply {
                        text = r.name
                        setTextColor(colorOnSurface)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    })
                    if (!r.isDir) {
                        addView(TextView(activity).apply {
                            text = FileUtils.formatSize(r.size)
                            setTextColor(colorMuted)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
                        })
                    }
                }
                rowView.addView(chk)
                rowView.addView(ico)
                rowView.addView(txtCol)
                rowView.setOnClickListener {
                    if (r.isDir && selected.isEmpty()) {
                        if (searchWrap.visibility == View.VISIBLE) {
                            searchInput.setText("")
                            searchWrap.visibility = View.GONE
                        }
                        loadFolderFn?.invoke(r.vpath, true)
                    } else {
                        if (!selected.add(r.vpath)) selected.remove(r.vpath)
                        syncRowVisual()
                        syncHeaderState()
                    }
                }
                listCol.addView(rowView)
            }
        }

        fun fetchAuthedGet(appCtx: Context, path: String, timeoutMs: Int): Pair<Int, String>? {
            var resp = runCatching {
                SupaBeamRadar.httpRequestText(appCtx, activeHost, peer.port, "GET", path, activeTok, null, timeoutMs)
            }.getOrNull()
            if (resp != null && resp.first == 401) {
                activeTok = SupaBeamRadar.requestApprovalBlocking(appCtx, activeHost, peer.port) { !sheet.isShowing } ?: ""
                if (activeTok.isNotEmpty()) {
                    resp = runCatching {
                        SupaBeamRadar.httpRequestText(appCtx, activeHost, peer.port, "GET", path, activeTok, null, timeoutMs)
                    }.getOrNull()
                }
            }
            return resp
        }

        fun loadFolder(targetPath: String, pushHistory: Boolean) {
            val appCtx = activity.applicationContext
            subTv.text = activity.getString(R.string.beam_loading)
            AppExecutors.io {
                if (peer.viaAirRadar && peer.ssid.isNotEmpty() && SupaBeamRadar.specifierNetwork == null) {
                    val conn = SupaBeamRadar.connectPeerNetworkBlocking(appCtx, peer.ssid, peer.pass)
                    if (conn == null) {
                        mainHandler.post {
                            if (sheet.isShowing) sheet.dismiss()
                            Notify.show(activity, activity.getString(R.string.beam_connection_cancelled), error = true)
                        }
                        return@io
                    }
                    activeHost = conn.second
                }
                var actualPath = targetPath
                if (actualPath.isEmpty()) {
                    val boot = fetchAuthedGet(appCtx, "/api/bootstrap", 3_500)
                    if (boot != null && boot.first == 200) {
                        runCatching {
                            val bj = JSONObject(boot.second)
                            actualPath = bj.optString("defaultPath", "vol0").ifEmpty { "vol0" }
                            curWritable = bj.optBoolean("writable", curWritable)
                            defaultUploadVpath = bj.optString("uploadPath", defaultUploadVpath).ifEmpty { defaultUploadVpath }
                        }
                    }
                    if (actualPath.isEmpty()) actualPath = "vol0"
                }

                val enc = URLEncoder.encode(actualPath, "UTF-8")
                val resp = fetchAuthedGet(appCtx, "/api/list?p=$enc", 3_500)
                if (resp == null || resp.first != 200) {
                    mainHandler.post { subTv.text = activity.getString(R.string.beam_load_failed) }
                    return@io
                }

                var rows = ArrayList<RemoteRow>()
                var folderLabel = peer.device
                var folderWritable = curWritable
                runCatching {
                    val j = JSONObject(resp.second)
                    folderWritable = j.optBoolean("writable", curWritable)
                    val crumbs = j.optJSONArray("crumbs")
                    if (crumbs != null && crumbs.length() > 0) {
                        folderLabel = crumbs.optJSONObject(crumbs.length() - 1)?.optString("label", peer.device) ?: peer.device
                    }
                    rows = parseRemoteRows(j.optJSONArray("items"))
                }
                rows.sortWith(compareByDescending<RemoteRow> { it.isDir }.thenBy { it.name.lowercase(Locale.ROOT) })

                mainHandler.post {
                    if (!sheet.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                    if (pushHistory && curVpath.isNotEmpty() && curVpath != actualPath) {
                        navStack.add(curVpath)
                    }
                    curVpath = actualPath
                    curWritable = folderWritable
                    val hint = activity.getString(
                        if (rows.size == 1) R.string.beam_items_one else R.string.beam_items_many,
                        rows.size
                    )
                    renderRows(rows, folderLabel, hint)
                }
            }
        }
        loadFolderFn = ::loadFolder

        fun runRemoteSearch(q: String) {
            val trimmed = q.trim()
            if (trimmed.isEmpty()) {
                loadFolder(curVpath, pushHistory = false)
                return
            }
            val appCtx = activity.applicationContext
            subTv.text = activity.getString(R.string.beam_searching)
            AppExecutors.io {
                val encQ = URLEncoder.encode(trimmed, "UTF-8")
                val resp = fetchAuthedGet(appCtx, "/api/search?q=$encQ", 4_000)
                if (resp == null || resp.first != 200) {
                    mainHandler.post { subTv.text = activity.getString(R.string.beam_search_unavailable) }
                    return@io
                }
                val rows = runCatching {
                    parseRemoteRows(JSONObject(resp.second).optJSONArray("items"))
                }.getOrDefault(ArrayList())
                mainHandler.post {
                    if (!sheet.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                    renderRows(
                        rows,
                        activity.getString(R.string.beam_results_n, rows.size),
                        activity.getString(R.string.beam_matches_for, rows.size, trimmed)
                    )
                }
            }
        }

        btnSearchToggle.setOnClickListener {
            if (searchWrap.visibility == View.VISIBLE) {
                searchInput.setText("")
                searchWrap.visibility = View.GONE
                syncHeaderState()
                loadFolder(curVpath, pushHistory = false)
            } else {
                searchWrap.visibility = View.VISIBLE
                syncHeaderState()
                searchInput.requestFocus()
            }
        }
        btnSearchClose.setOnClickListener {
            searchInput.setText("")
            searchWrap.visibility = View.GONE
            syncHeaderState()
            loadFolder(curVpath, pushHistory = false)
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchRun?.let { mainHandler.removeCallbacks(it) }
                val q = s?.toString().orEmpty()
                if (searchWrap.visibility != View.VISIBLE) return
                val r = Runnable { runRemoteSearch(q) }
                searchRun = r
                mainHandler.postDelayed(r, 220L)
            }
        })

        btnBack.setOnClickListener {
            if (navStack.isNotEmpty()) {
                val prev = navStack.removeAt(navStack.lastIndex)
                loadFolder(prev, pushHistory = false)
            }
        }

        btnSend.setOnClickListener {
            if (!curWritable || curVpath.isEmpty()) return@setOnClickListener
            activity.pickDocumentsForUpload { uris ->
                if (uris.isEmpty() || !sheet.isShowing) return@pickDocumentsForUpload
                val targetDir = if (curVpath == "vol0") defaultUploadVpath else curVpath
                val reloadDir = curVpath
                SupaBeamPull.pushUrisToPeer(
                    activity = activity,
                    host = activeHost,
                    port = peer.port,
                    token = activeTok,
                    remoteDirVpath = targetDir,
                    uris = uris,
                    peerDevice = peer.device,
                    onProgressUi = { prog -> renderTransferProgress(prog) },
                    onDone = { count ->
                        renderTransferProgress(null)
                        if (count > 0 && sheet.isShowing) {
                            loadFolder(reloadDir, pushHistory = false)
                        }
                    }
                )
            }
        }

        btnSave.setOnClickListener {
            val targets = when {
                selected.isNotEmpty() -> selected.toList()
                curVpath.contains('/') -> listOf(curVpath)
                else -> return@setOnClickListener
            }
            WifiTransferSheet.chooseReceiveDestination(activity) { destDir ->
                onStartedPull?.invoke()
                sheet.dismiss()
                SupaBeamPull.pullToSupaFile(
                    activity = activity,
                    host = activeHost,
                    port = peer.port,
                    token = activeTok,
                    vpaths = targets,
                    destDir = destDir
                )
            }
        }

        sheet.setOnDismissListener {
            searchRun?.let { mainHandler.removeCallbacks(it) }
            SupaBeamRadar.browseSessionActive = false
            SupaBeamPull.releasePeerNetworkIfIdle(activity)
        }

        sheet.show()
        loadFolder("", pushHistory = false)
    }
}

