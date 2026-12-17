package com.supafile.app.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.card.MaterialCardView
import com.supafile.app.R
import java.util.WeakHashMap

/**
 * Unified top-centered notice dispatcher across SupaFile.
 *
 * Every in-app notice renders in the exact same top-centered slot right below
 * the top bar (whether invoked from [NoticeHost], a dialog/sheet `ContextWrapper`,
 * or secondary activities such as `MediaActivity` and `TextActivity`).
 */
interface NoticeHost {
    fun showNotice(
        message: String,
        actionLabel: String? = null,
        error: Boolean = false,
        topCentered: Boolean = true,
        iconRes: Int = 0,
        action: (() -> Unit)? = null
    )
}

object Notify {

    private val handler = Handler(Looper.getMainLooper())
    private val activitySlots = WeakHashMap<Activity, FrameLayout>()
    private val activityHideRunnables = WeakHashMap<Activity, Runnable>()

    fun show(
        context: Context,
        message: String,
        actionLabel: String? = null,
        error: Boolean = false,
        topCentered: Boolean = true,
        iconRes: Int = 0,
        action: (() -> Unit)? = null
    ) {
        val host = findNoticeHost(context)
        if (host != null) {
            host.showNotice(
                message = message,
                actionLabel = actionLabel,
                error = error,
                topCentered = topCentered,
                iconRes = iconRes,
                action = action
            )
            return
        }
        val activity = findActivity(context)
        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            showActivityTopNotice(
                activity = activity,
                message = message,
                actionLabel = actionLabel,
                error = error,
                iconRes = iconRes,
                action = action
            )
            return
        }
        val toast = Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT)
        toast.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, (64 * context.resources.displayMetrics.density).toInt())
        toast.show()
    }

    /**
     * Renders [R.layout.chip_notice] in the unified top-centered position on any [Activity]
     * (used by secondary screens like `MediaActivity` and `TextActivity`).
     */
    fun showActivityTopNotice(
        activity: Activity,
        message: String,
        actionLabel: String? = null,
        error: Boolean = false,
        iconRes: Int = 0,
        action: (() -> Unit)? = null
    ) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            val contentRoot = activity.findViewById<ViewGroup>(android.R.id.content) ?: return@runOnUiThread
            val density = activity.resources.displayMetrics.density
            val sysTop = ViewCompat.getRootWindowInsets(contentRoot)
                ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                ?.top ?: 0
            val marginH = (20 * density).toInt()
            val marginTop = sysTop + (60 * density).toInt()

            var slot = activitySlots[activity]
            if (slot == null || slot.parent !== contentRoot) {
                slot = FrameLayout(activity).apply {
                    clipChildren = false
                    clipToPadding = false
                    elevation = 16f * density
                }
                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ).apply {
                    leftMargin = marginH
                    rightMargin = marginH
                    topMargin = marginTop
                }
                contentRoot.addView(slot, lp)
                activitySlots[activity] = slot
            } else {
                (slot.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                    if (lp.topMargin != marginTop) {
                        lp.topMargin = marginTop
                        slot.layoutParams = lp
                    }
                }
                slot.bringToFront()
            }

            activityHideRunnables.remove(activity)?.let { handler.removeCallbacks(it) }

            val existing = slot.getChildAt(0) as? MaterialCardView
            val card = existing ?: (LayoutInflater.from(activity)
                .inflate(R.layout.chip_notice, slot, false) as MaterialCardView).also { inflated ->
                slot.removeAllViews()
                slot.addView(
                    inflated,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER_HORIZONTAL
                    )
                )
            }

            val dismissNow: () -> Unit = {
                activityHideRunnables.remove(activity)?.let { handler.removeCallbacks(it) }
                card.visibility = View.GONE
            }

            bindCard(
                card = card,
                themeRef = slot,
                message = message,
                actionLabel = actionLabel,
                error = error,
                iconRes = iconRes,
                action = action,
                onDismiss = dismissNow
            )

            card.visibility = View.VISIBLE
            val duration = if (!actionLabel.isNullOrBlank() && action != null) 4500L else 2800L
            val hideTask = Runnable { dismissNow() }
            activityHideRunnables[activity] = hideTask
            handler.postDelayed(hideTask, duration)
        }
    }

    fun bindCard(
        card: MaterialCardView,
        themeRef: View,
        message: String,
        actionLabel: String?,
        error: Boolean,
        iconRes: Int,
        action: (() -> Unit)?,
        onDismiss: () -> Unit
    ) {
        val density = card.resources.displayMetrics.density
        val bgColor = if (error) {
            ThemeHelper.resolveColor(themeRef, "colorErrorContainer", 0xFFF9DEDC.toInt())
        } else {
            ThemeHelper.resolveColor(themeRef, "colorSurfaceContainerHighest", 0xFF2B2930.toInt())
        }
        val fgColor = if (error) {
            ThemeHelper.resolveColor(themeRef, "colorOnErrorContainer", 0xFF410E0B.toInt())
        } else {
            ThemeHelper.resolveColor(themeRef, "colorOnSurface", 0xFFE6E1E5.toInt())
        }
        val actionColor = if (error) {
            ThemeHelper.resolveColor(themeRef, "colorOnErrorContainer", 0xFF410E0B.toInt())
        } else {
            ThemeHelper.resolveColor(themeRef, "colorPrimary", 0xFFD0BCFF.toInt())
        }

        card.setCardBackgroundColor(bgColor)
        val iconNotice = card.findViewById<ImageView>(R.id.icon_notice)
        if (iconNotice != null) {
            if (iconRes != 0) {
                iconNotice.setImageResource(iconRes)
                iconNotice.imageTintList = ColorStateList.valueOf(fgColor)
                iconNotice.visibility = View.VISIBLE
            } else {
                iconNotice.visibility = View.GONE
            }
        }

        val hasAction = !actionLabel.isNullOrBlank() && action != null
        val textNotice = card.findViewById<TextView>(R.id.text_notice)
        val textAction = card.findViewById<TextView>(R.id.text_notice_action)
        textNotice.maxWidth = ((if (hasAction) 212 else 284) * density).toInt()
        textNotice.text = message
        textNotice.setTextColor(fgColor)

        if (hasAction) {
            textAction.text = actionLabel
            textAction.setTextColor(actionColor)
            textAction.visibility = View.VISIBLE
            textAction.setOnClickListener {
                onDismiss()
                action?.invoke()
            }
        } else {
            textAction.visibility = View.GONE
            textAction.setOnClickListener(null)
        }
    }

    private fun findNoticeHost(context: Context?): NoticeHost? {
        var cur = context
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is NoticeHost) return cur
            cur = (cur as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    private fun findActivity(context: Context?): Activity? {
        var cur = context
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is Activity) return cur
            cur = (cur as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }
}

