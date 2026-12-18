package com.supafile.app.ui

import android.content.res.ColorStateList
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.card.MaterialCardView
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.SupaBeamPull
import com.supafile.app.engine.WifiTransferServer
import com.supafile.app.util.ThemeHelper
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * Compact active-session & transfer pill for `MainActivity`:
 *  - Inflates SupaFile's native `R.layout.chip_notice` (`100dp` capsule, `wrap_content`, centered
 *    horizontally below `top_bar`) so it matches SupaFile top popups pixel-for-pixel.
 *  - Performs **zero** background radio scans or network probes.
 */
object SupaBeamRadarBanner {

    private var hostRef: WeakReference<MainActivity>? = null
    private var hostResumed = false

    private var bannerHostActivity: WeakReference<MainActivity>? = null
    private var pillCard: MaterialCardView? = null
    private var textView: TextView? = null
    private var blockView: TextView? = null
    private var actionView: TextView? = null
    private var announcedAuthId: String? = null

    private val uiRefresh: () -> Unit = {
        hostRef?.get()?.let { act ->
            act.runOnUiThread { if (hostResumed) render(act) }
        }
    }

    fun onHostResumed(activity: MainActivity) {
        hostRef = WeakReference(activity)
        hostResumed = true
        SupaBeamPull.addProgressListener(uiRefresh)
        WifiTransferServer.addStateListener(uiRefresh)
        WifiTransferServer.addProgressListener(uiRefresh)
        render(activity)
    }

    fun onHostStopped(activity: MainActivity) {
        if (hostRef?.get() === activity) hostResumed = false
        SupaBeamPull.removeProgressListener(uiRefresh)
        WifiTransferServer.removeStateListener(uiRefresh)
        WifiTransferServer.removeProgressListener(uiRefresh)
    }

    fun syncVisibility(activity: MainActivity) {
        if (hostResumed) render(activity)
    }

    private fun ensurePill(activity: MainActivity): MaterialCardView? {
        val existing = pillCard
        if (existing != null && bannerHostActivity?.get() === activity && existing.parent != null) {
            return existing
        }
        val topBar = activity.findViewById<View>(R.id.top_bar) ?: return null
        val stack = topBar.parent as? LinearLayout ?: return null
        val d = activity.resources.displayMetrics.density
        fun dp(v: Float) = (v * d).roundToInt()

        val bg = ThemeHelper.resolveColor(activity, "colorSurfaceContainerHighest")
        val fg = ThemeHelper.resolveColor(activity, "colorOnSurface")
        val primary = ThemeHelper.resolveColor(activity, "colorPrimary")
        val error = ThemeHelper.resolveColor(activity, "colorError")

        val card = LayoutInflater.from(activity)
            .inflate(R.layout.chip_notice, stack, false) as MaterialCardView
        card.visibility = View.GONE
        card.setCardBackgroundColor(bg)
        card.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            marginStart = dp(16f)
            marginEnd = dp(16f)
            topMargin = dp(2f)
            bottomMargin = dp(4f)
        }
        card.setOnClickListener { WifiTransferSheet.show(activity) }

        card.findViewById<ImageView>(R.id.icon_notice)?.apply {
            setImageResource(R.drawable.ic_supabeam)
            imageTintList = ColorStateList.valueOf(primary)
            visibility = View.VISIBLE
        }
        val txt = card.findViewById<TextView>(R.id.text_notice).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(208f)
            setTextColor(fg)
        }
        val act = card.findViewById<TextView>(R.id.text_notice_action).apply {
            setTextColor(primary)
            visibility = View.VISIBLE
            minimumHeight = dp(48f)
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val innerRow = card.getChildAt(0) as? LinearLayout
        val blk = TextView(activity).apply {
            text = activity.getString(R.string.beam_block)
            visibility = View.GONE
            setTextColor(error)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, act.textSize)
            typeface = act.typeface
            minimumHeight = dp(48f)
            gravity = android.view.Gravity.CENTER_VERTICAL
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12f) }
        }
        if (innerRow != null) {
            val actIdx = innerRow.indexOfChild(act).coerceAtLeast(0)
            innerRow.addView(blk, actIdx)
        }

        val topIdx = stack.indexOfChild(topBar).coerceAtLeast(0)
        stack.addView(card, (topIdx + 1).coerceAtMost(stack.childCount))

        bannerHostActivity = WeakReference(activity)
        pillCard = card
        textView = txt
        blockView = blk
        actionView = act
        return card
    }

    private fun render(activity: MainActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val pull = SupaBeamPull.currentProgress
        val hostActive = WifiTransferServer.isRunning()
        if ((!hostActive && pull == null) ||
            WifiTransferSheet.isSheetOpen() ||
            !activity.canShowSupaBeamRadarBanner()
        ) {
            pillCard?.visibility = View.GONE
            return
        }

        val card = ensurePill(activity) ?: return
        val txt = textView ?: return
        val blk = blockView ?: return
        val act = actionView ?: return

        val pendingAuth = if (hostActive) SupaBeamUi.pendingAuthOrNull() else null

        when {
            pendingAuth != null -> {
                if (pendingAuth.id != announcedAuthId) {
                    announcedAuthId = pendingAuth.id
                    card.announceForAccessibility(
                        activity.getString(R.string.beam_allow_client, pendingAuth.clientLabel)
                    )
                }
                txt.text = activity.getString(R.string.beam_allow_client, pendingAuth.clientLabel)
                blk.visibility = View.VISIBLE
                blk.setOnClickListener { WifiTransferServer.resolveClientAuth(pendingAuth.id, approve = false) }
                act.text = activity.getString(R.string.beam_approve)
                act.setOnClickListener { WifiTransferServer.resolveClientAuth(pendingAuth.id, approve = true) }
            }
            pull != null -> {
                announcedAuthId = null
                txt.text = SupaBeamPull.formatPullSummary(pull).first
                blk.visibility = View.GONE
                act.text = activity.getString(android.R.string.cancel)
                act.setOnClickListener { SupaBeamPull.cancel() }
            }
            else -> {
                announcedAuthId = null
                blk.visibility = View.GONE
                val sp = WifiTransferServer.activeProgress
                if (sp != null) {
                    val verb = activity.getString(if (sp.incoming) R.string.beam_verb_receiving else R.string.beam_verb_sending)
                    val pct = if (sp.totalBytes > 0L) {
                        " (${((sp.doneBytes * 100L) / sp.totalBytes).coerceIn(0L, 100L)}%)"
                    } else ""
                    txt.text = "$verb ${sp.fileName}$pct"
                } else {
                    val peers = maxOf(WifiTransferServer.activeClientCount(), WifiTransferServer.hotspotPeerCount())
                    txt.text = if (peers > 0) {
                        activity.getString(R.string.beam_connected_summary, peers)
                    } else {
                        activity.getString(R.string.beam_active_summary)
                    }
                }
                act.text = activity.getString(R.string.beam_stop)
                act.setOnClickListener { WifiTransferServer.stop() }
            }
        }
        card.visibility = View.VISIBLE
    }
}

