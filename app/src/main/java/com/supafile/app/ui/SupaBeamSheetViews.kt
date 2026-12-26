package com.supafile.app.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.WifiTransferServer
import com.supafile.app.model.FileUtils
import com.supafile.app.util.ThemeHelper
import androidx.core.view.ViewCompat
import kotlin.math.roundToInt

/**
 * Lean, zero-animator view hierarchy for [WifiTransferSheet].
 */
internal class SupaBeamSheetViews(
    private val activity: MainActivity
) {
    companion object {
        fun roundedBg(color: Int, radiusPx: Int) = GradientDrawable().apply {
            cornerRadius = radiusPx.toFloat()
            setColor(color)
        }

        fun outlinedBg(fillColor: Int, strokeColor: Int, strokePx: Int, radiusPx: Int) =
            GradientDrawable().apply {
                cornerRadius = radiusPx.toFloat()
                setColor(fillColor)
                setStroke(strokePx, strokeColor)
            }
    }

    private val density = activity.resources.displayMetrics.density
    fun dp(v: Float): Int = (v * density).roundToInt()

    private fun fullWidthLp(topDp: Float = 0f, bottomDp: Float = 0f) =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (topDp != 0f) topMargin = dp(topDp)
            if (bottomDp != 0f) bottomMargin = dp(bottomDp)
        }

    private fun label(
        sp: Float,
        color: Int,
        bold: Boolean = false,
        lines: Int = 1,
        ellipsizeAt: TextUtils.TruncateAt = TextUtils.TruncateAt.END
    ) = TextView(activity).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (lines > 0) {
            maxLines = lines
            ellipsize = ellipsizeAt
        }
    }

    val colorSurface = ThemeHelper.resolveColor(activity, "colorSurfaceContainerLow")
    val colorCard = ThemeHelper.resolveColor(activity, "colorSurfaceContainerHigh")
    val colorPrimary = ThemeHelper.resolveColor(activity, "colorPrimary")
    val colorOnPrimary = ThemeHelper.resolveColor(activity, "colorOnPrimary")
    val colorOnSurface = ThemeHelper.resolveColor(activity, "colorOnSurface")
    val colorMuted = ThemeHelper.resolveColor(activity, "colorOnSurfaceVariant")
    val colorError = ThemeHelper.resolveColor(activity, "colorError")

    val scroller = ScrollView(activity).apply {
        isFillViewport = false
        isVerticalScrollBarEnabled = false
        setBackgroundColor(colorSurface)
    }

    private val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18f), dp(10f), dp(18f), dp(20f))
    }

    val powerSwitch = MaterialSwitch(activity).apply {
        contentDescription = activity.getString(R.string.wifi_transfer_title)
        isChecked = WifiTransferServer.isRunning() || WifiTransferServer.hotspotStarting
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
    }

    val statusText = label(12.2f, colorMuted).apply {
        text = activity.getString(R.string.beam_status_idle)
        setPadding(0, dp(3f), 0, 0)
    }

    val authBanner = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(dp(13f), dp(10f), dp(13f), dp(10f))
        background = outlinedBg(
            ColorUtils.setAlphaComponent(colorPrimary, 22),
            ColorUtils.setAlphaComponent(colorPrimary, 100),
            dp(1f).coerceAtLeast(1),
            dp(16f)
        )
        layoutParams = fullWidthLp(topDp = 10f)
    }
    val authBannerTitle = label(13f, colorOnSurface, bold = true, lines = 0)
    val authBannerSub = label(11.5f, colorMuted, lines = 0)
    val btnAuthBlock = label(12f, colorError, bold = true, lines = 0).apply {
        text = activity.getString(R.string.beam_block)
        setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
        minimumHeight = dp(48f)
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(4f) }
    }
    val btnAuthApprove = label(12f, colorOnPrimary, bold = true, lines = 0).apply {
        text = activity.getString(R.string.beam_approve)
        setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        minimumHeight = dp(48f)
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        background = roundedBg(colorPrimary, dp(99f))
    }

    val connectionCard = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(dp(15f), dp(14f), dp(15f), dp(18f))
        background = roundedBg(colorCard, dp(20f))
        layoutParams = fullWidthLp(topDp = 10f)
    }

    val startingGroup = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    val startingTitleText = label(13f, colorOnSurface, bold = true, lines = 0).apply {
        text = activity.getString(R.string.beam_starting_hotspot)
    }
    val activeConnWrap = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }

    // --- Segmented pill toggle (QR Code / Manual) ---
    val tabQrBtn = TextView(activity).apply {
        text = activity.getString(R.string.beam_tab_qr_code)
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        isClickable = true
        isFocusable = true
        minimumHeight = dp(36f)
        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    }
    val tabManualBtn = TextView(activity).apply {
        text = activity.getString(R.string.beam_tab_manual)
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        isClickable = true
        isFocusable = true
        minimumHeight = dp(36f)
        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    }
    val tabTrack = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        background = roundedBg(colorSurface, dp(99f))
        layoutParams = fullWidthLp(bottomDp = 14f)
        addView(tabQrBtn)
        addView(tabManualBtn)
    }

    // --- QR Code tab: centered large rounded-square QR + caption ---
    val qrImage = ImageView(activity).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = activity.getString(R.string.beam_qr_content_desc)
        layoutParams = LinearLayout.LayoutParams(dp(196f), dp(196f)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        background = roundedBg(Color.WHITE, dp(26f))
        setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
    }
    val qrCaptionText = label(12f, colorMuted).apply {
        text = activity.getString(R.string.beam_scan_to_join)
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, dp(9f), 0, 0)
    }
    val qrPane = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(qrImage)
        addView(qrCaptionText)
    }

    // --- Manual tab: outlined SSID / password boxes, monospace values ---
    val manualSsidLabel = label(10.5f, colorMuted, bold = true).apply {
        text = activity.getString(R.string.beam_manual_ssid_label)
    }
    val manualSsidValue = label(14.5f, colorOnSurface).apply {
        typeface = Typeface.MONOSPACE
        setPadding(0, dp(3f), 0, 0)
    }
    val manualSsidBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(13f), dp(10f), dp(13f), dp(10f))
        background = outlinedBg(colorSurface, ColorUtils.setAlphaComponent(colorMuted, 90), dp(1f).coerceAtLeast(1), dp(14f))
        addView(manualSsidLabel)
        addView(manualSsidValue)
    }
    val manualPassLabel = label(10.5f, colorMuted, bold = true).apply {
        text = activity.getString(R.string.beam_manual_pass_label)
    }
    val manualPassValue = label(14.5f, colorOnSurface).apply {
        typeface = Typeface.MONOSPACE
        setPadding(0, dp(3f), 0, 0)
    }
    val manualPassBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(13f), dp(10f), dp(13f), dp(10f))
        background = outlinedBg(colorSurface, ColorUtils.setAlphaComponent(colorMuted, 90), dp(1f).coerceAtLeast(1), dp(14f))
        layoutParams = fullWidthLp(topDp = 10f)
        addView(manualPassLabel)
        addView(manualPassValue)
    }
    val manualCaptionText = label(11.5f, colorMuted, lines = 2).apply {
        text = activity.getString(R.string.beam_manual_hint)
        setPadding(0, dp(10f), 0, 0)
    }
    val manualPane = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(manualSsidBox)
        addView(manualPassBox)
        addView(manualCaptionText)
    }

    // --- Bottom status pill: dot + "Waiting for device to join…" ---
    val statusDot = View(activity).apply {
        background = roundedBg(colorMuted, dp(99f))
        layoutParams = LinearLayout.LayoutParams(dp(8f), dp(8f))
    }
    val statusPillText = label(12f, colorMuted).apply {
        text = activity.getString(R.string.beam_waiting_join)
        setPadding(dp(8f), 0, 0, 0)
    }
    val statusPill = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
        background = roundedBg(colorSurface, dp(99f))
        layoutParams = fullWidthLp(topDp = 14f, bottomDp = 2f)
        addView(statusDot)
        addView(statusPillText)
    }

    fun selectTab(qr: Boolean) {
        tabQrBtn.background = if (qr) roundedBg(colorPrimary, dp(99f)) else null
        tabManualBtn.background = if (qr) null else roundedBg(colorPrimary, dp(99f))
        tabQrBtn.setTextColor(if (qr) colorOnPrimary else colorMuted)
        tabManualBtn.setTextColor(if (qr) colorMuted else colorOnPrimary)
        tabQrBtn.setTypeface(null, if (qr) Typeface.BOLD else Typeface.NORMAL)
        tabManualBtn.setTypeface(null, if (qr) Typeface.NORMAL else Typeface.BOLD)
        qrPane.visibility = if (qr) View.VISIBLE else View.GONE
        manualPane.visibility = if (qr) View.GONE else View.VISIBLE
    }

    fun setStatusDotColor(color: Int) {
        statusDot.background = roundedBg(color, dp(99f))
    }

    val progressBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
        background = roundedBg(colorSurface, dp(14f))
        layoutParams = fullWidthLp(topDp = 10f)
    }
    private val progressTitleText = label(12f, colorOnSurface, bold = true, ellipsizeAt = TextUtils.TruncateAt.MIDDLE).apply {
        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) }
    }
    private val btnCancelStream = label(11.5f, colorError, bold = true, lines = 0).apply {
        text = activity.getString(android.R.string.cancel)
        setPadding(dp(12f), dp(12f), dp(2f), dp(12f))
        minimumHeight = dp(48f)
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        setOnClickListener { WifiTransferServer.activeProgress?.cancelFlag?.set(true) }
    }
    private val progressBar = LinearProgressIndicator(activity).apply {
        max = 100
        trackCornerRadius = dp(99f)
        trackThickness = dp(5f)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setIndicatorColor(colorPrimary)
        trackColor = ColorUtils.setAlphaComponent(colorPrimary, 36)
        layoutParams = fullWidthLp(topDp = 6f)
    }

    val receivedBar = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
        background = roundedBg(colorCard, dp(14f))
        layoutParams = fullWidthLp(topDp = 8f)
    }
    val receivedBarText = label(12f, colorOnSurface, bold = true).apply {
        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) }
    }
    val btnOpenReceived = label(12f, colorPrimary, bold = true, lines = 0).apply {
        text = activity.getString(R.string.action_open)
        setPadding(dp(12f), dp(12f), dp(2f), dp(12f))
        minimumHeight = dp(48f)
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
    }

    val otgAccessCard = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(dp(15f), dp(11f), dp(15f), dp(11f))
        background = roundedBg(colorCard, dp(20f))
        layoutParams = fullWidthLp(topDp = 10f)
    }
    val otgAccessTitle = label(10.5f, colorMuted, bold = true).apply {
        text = activity.getString(R.string.beam_beaming)
        letterSpacing = 0.05f
        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    }
    val btnClearStaged = label(11.8f, colorPrimary, bold = true, lines = 0).apply {
        text = activity.getString(R.string.beam_clear_selection)
        visibility = View.GONE
        setPadding(dp(12f), dp(12f), dp(2f), dp(12f))
        minimumHeight = dp(48f)
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
    }
    val otgScopeChips = ChipGroup(activity).apply {
        isSingleSelection = true
        isSelectionRequired = true
    }

    val peerReceiveCard = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(dp(15f), dp(12f), dp(13f), dp(12f))
        background = roundedBg(colorCard, dp(20f))
        layoutParams = fullWidthLp(topDp = 10f)
    }
    val peerTitleText = label(13.5f, colorOnSurface, bold = true)
    val peerSubText = label(11.8f, colorMuted, lines = 2).apply {
        setPadding(0, dp(2f), 0, 0)
    }
    val peerActionBtn = MaterialButton(activity).apply {
        insetTop = 0
        insetBottom = 0
        minimumHeight = 0
        minHeight = dp(48f)
        cornerRadius = dp(11f)
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTypeface(typeface, Typeface.BOLD)
        setBackgroundColor(colorPrimary)
        setTextColor(colorOnPrimary)
        setPadding(dp(14f), 0, dp(14f), 0)
    }

    init {
        scroller.addView(root)
        root.addView(View(activity).apply {
            background = roundedBg(ColorUtils.setAlphaComponent(colorMuted, 75), dp(4f))
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10f)
            }
        })
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(20f, colorOnSurface, bold = true, lines = 0).apply {
                text = activity.getString(R.string.wifi_transfer_title)
                ViewCompat.setAccessibilityHeading(this, true)
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            })
            addView(powerSwitch)
        })
        root.addView(statusText)

        authBanner.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) }
            addView(authBannerTitle)
            addView(authBannerSub)
        })
        authBanner.addView(btnAuthBlock)
        authBanner.addView(btnAuthApprove)
        root.addView(authBanner)

        startingGroup.addView(startingTitleText)
        startingGroup.addView(LinearProgressIndicator(activity).apply {
            isIndeterminate = true
            trackCornerRadius = dp(99f)
            trackThickness = dp(4f)
            setIndicatorColor(colorPrimary)
            trackColor = ColorUtils.setAlphaComponent(colorPrimary, 36)
            layoutParams = fullWidthLp(topDp = 9f)
        })
        connectionCard.addView(startingGroup)

        selectTab(qr = true)
        tabQrBtn.setOnClickListener { selectTab(true) }
        tabManualBtn.setOnClickListener { selectTab(false) }
        activeConnWrap.addView(tabTrack)
        activeConnWrap.addView(qrPane)
        activeConnWrap.addView(manualPane)
        activeConnWrap.addView(statusPill)

        progressBox.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(progressTitleText)
            addView(btnCancelStream)
        })
        progressBox.addView(progressBar)
        activeConnWrap.addView(progressBox)
        connectionCard.addView(activeConnWrap)
        root.addView(connectionCard)

        receivedBar.addView(receivedBarText)
        receivedBar.addView(btnOpenReceived)
        root.addView(receivedBar)

        otgAccessCard.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(5f))
            addView(otgAccessTitle)
            addView(btnClearStaged)
        })
        otgAccessCard.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(otgScopeChips)
        })
        root.addView(otgAccessCard)

        peerReceiveCard.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10f) }
            addView(peerTitleText)
            addView(peerSubText)
        })
        peerReceiveCard.addView(peerActionBtn)
        root.addView(peerReceiveCard)
    }

    private fun setBarIndeterminateSafe(indet: Boolean) {
        if (progressBar.isIndeterminate == indet) return
        val prevVis = progressBar.visibility
        progressBar.visibility = View.INVISIBLE
        progressBar.isIndeterminate = indet
        progressBar.visibility = prevVis
    }

    fun updateProgressOnly() {
        if (activity.isFinishing || activity.isDestroyed) return
        val prog = if (WifiTransferServer.isRunning()) WifiTransferServer.activeProgress else null
        if (prog == null) {
            progressBox.visibility = View.GONE
            return
        }
        progressBox.visibility = View.VISIBLE
        val verb = activity.getString(if (prog.incoming) R.string.beam_verb_receiving else R.string.beam_verb_sending)
        val spd = if (prog.speedBytesPerSec > 0L) " · ${FileUtils.formatSize(prog.speedBytesPerSec)}/s" else ""
        if (prog.totalBytes > 0L) {
            setBarIndeterminateSafe(false)
            val pct = ((prog.doneBytes * 100L) / prog.totalBytes).toInt().coerceIn(0, 100)
            progressBar.progress = pct
            progressTitleText.text = "$verb ${prog.fileName}$spd ($pct%)"
        } else {
            setBarIndeterminateSafe(true)
            progressTitleText.text = "$verb ${prog.fileName}$spd"
        }
    }
}

