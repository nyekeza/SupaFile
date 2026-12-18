package com.supafile.app.ui

import android.view.View
import android.view.animation.PathInterpolator
import android.widget.ScrollView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.supafile.app.MainActivity
import kotlin.math.roundToInt

/**
 * Hides the floating bottom navigation pill (Home · Browse · Search) and the FAB stack
 * on downward scroll and restores them on upward scroll while keeping selection bars pinned.
 * The top app bar is intentionally NOT auto-hidden: it is part of the shared vertical layout
 * stack, and collapsing it per-frame fights the ongoing scroll gesture (content coupling
 * jitter); a coordinated offset behavior would be required for that — not worth the risk here.
 */
internal class BottomChromeAutoHide(
    private val bottomBar: View,
    private val tabHome: View,
    private val tabBrowse: View,
    private val tabSearch: View,
    private val fabColumn: View,
    private val fabMain: View,
    private val fabClipboardWrap: View,
    private val fabClipboard: View
) {

    var isHidden: Boolean = false
        private set

    private var scrollAccumPx: Int = 0
    private var bottomBarActive: Boolean = true
    private var fabColumnActive: Boolean = false
    private var pinnedBySelection: Boolean = false
    private var lastContextKey: String = ""

    private val density: Float = bottomBar.resources.displayMetrics.density
    private val hideThresholdPx: Int = (18f * density).roundToInt()
    private val showThresholdPx: Int = -(12f * density).roundToInt()
    private val slideDistancePx: Float = 92f * density

    private val hideCurve = PathInterpolator(0.4f, 0f, 1f, 1f)
    private val showCurve = PathInterpolator(0f, 0f, 0.2f, 1f)

    /**
     * Synchronizes active state from `MainActivity.syncChrome()`.
     * Resets scroll-hidden state whenever navigation context, selection state, or
     * clipboard state changes, while preserving hidden state across passive title/count refreshes.
     */
    fun syncFromChrome(
        contextKey: String,
        showBottomBar: Boolean,
        showAnyFab: Boolean,
        selecting: Boolean
    ) {
        val contextChanged = contextKey != lastContextKey
        lastContextKey = contextKey
        bottomBarActive = showBottomBar
        fabColumnActive = showAnyFab
        pinnedBySelection = selecting

        if (selecting || (!showBottomBar && !showAnyFab) || contextChanged) {
            applyState(hidden = false, animate = false)
            return
        }

        // Preserve current scroll-hidden state across passive refreshes in the same folder/screen
        applyState(hidden = isHidden, animate = false)
    }

    fun show(animate: Boolean = true) {
        scrollAccumPx = 0
        applyState(hidden = false, animate = animate)
    }

    fun onScrolled(dy: Int, atTop: Boolean, atBottom: Boolean = false) {
        if (pinnedBySelection || (!bottomBarActive && !fabColumnActive)) {
            if (isHidden) applyState(hidden = false, animate = false)
            return
        }
        if (atTop) {
            scrollAccumPx = 0
            if (isHidden) applyState(hidden = false, animate = true)
            return
        }
        // End-of-list bounce springs the list in the opposite direction for several
        // frames; those dy values must not trigger a spurious restore/hide cycle.
        if (atBottom) {
            scrollAccumPx = 0
            return
        }
        if (dy == 0) return

        if ((dy > 0 && scrollAccumPx < 0) || (dy < 0 && scrollAccumPx > 0)) {
            scrollAccumPx = 0
        }
        scrollAccumPx += dy

        if (!isHidden && scrollAccumPx > hideThresholdPx) {
            scrollAccumPx = 0
            applyState(hidden = true, animate = true)
        } else if (isHidden && scrollAccumPx < showThresholdPx) {
            scrollAccumPx = 0
            applyState(hidden = false, animate = true)
        }
    }

    private fun applyState(hidden: Boolean, animate: Boolean) {
        val stateChanged = isHidden != hidden
        isHidden = hidden
        scrollAccumPx = 0

        setClickability(enabled = !hidden)

        // 1. Bottom bar (`[Home | Browse]` + `[Search]`)
        bottomBar.animate().cancel()
        if (!bottomBarActive) {
            bottomBar.translationY = 0f
            bottomBar.alpha = 1f
            bottomBar.scaleX = 1f
            bottomBar.scaleY = 1f
            bottomBar.visibility = View.GONE
        } else if (hidden) {
            if (animate && stateChanged && bottomBar.visibility == View.VISIBLE) {
                bottomBar.animate()
                    .translationY(slideDistancePx)
                    .alpha(0f)
                    .scaleX(0.93f)
                    .scaleY(0.93f)
                    .setDuration(180L)
                    .setInterpolator(hideCurve)
                    .withEndAction {
                        if (isHidden && bottomBarActive) {
                            bottomBar.visibility = View.INVISIBLE
                        }
                    }
                    .start()
            } else {
                bottomBar.translationY = slideDistancePx
                bottomBar.alpha = 0f
                bottomBar.scaleX = 0.93f
                bottomBar.scaleY = 0.93f
                bottomBar.visibility = View.INVISIBLE
            }
        } else {
            bottomBar.visibility = View.VISIBLE
            if (animate && stateChanged) {
                bottomBar.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(195L)
                    .setInterpolator(showCurve)
                    .start()
            } else {
                bottomBar.translationY = 0f
                bottomBar.alpha = 1f
                bottomBar.scaleX = 1f
                bottomBar.scaleY = 1f
            }
        }

        // 2. FAB column (`Clipboard` + `+`/Extract) — glides in exact lockstep with bottomBar
        fabColumn.animate().cancel()
        if (!fabColumnActive) {
            fabColumn.translationY = 0f
            fabColumn.alpha = 1f
            fabColumn.scaleX = 1f
            fabColumn.scaleY = 1f
            fabColumn.visibility = View.GONE
        } else if (hidden) {
            if (animate && stateChanged && fabColumn.visibility == View.VISIBLE) {
                fabColumn.animate()
                    .translationY(slideDistancePx)
                    .alpha(0f)
                    .scaleX(0.88f)
                    .scaleY(0.88f)
                    .setDuration(180L)
                    .setInterpolator(hideCurve)
                    .withEndAction {
                        if (isHidden && fabColumnActive) {
                            fabColumn.visibility = View.INVISIBLE
                        }
                    }
                    .start()
            } else {
                fabColumn.translationY = slideDistancePx
                fabColumn.alpha = 0f
                fabColumn.scaleX = 0.88f
                fabColumn.scaleY = 0.88f
                fabColumn.visibility = View.INVISIBLE
            }
        } else {
            fabColumn.visibility = View.VISIBLE
            if (animate && stateChanged) {
                fabColumn.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(195L)
                    .setInterpolator(showCurve)
                    .start()
            } else {
                fabColumn.translationY = 0f
                fabColumn.alpha = 1f
                fabColumn.scaleX = 1f
                fabColumn.scaleY = 1f
            }
        }
    }

    private fun setClickability(enabled: Boolean) {
        tabHome.isClickable = enabled
        tabBrowse.isClickable = enabled
        tabSearch.isClickable = enabled
        fabMain.isClickable = enabled
        fabClipboard.isClickable = enabled
        fabClipboardWrap.isClickable = enabled
        fabClipboardWrap.isLongClickable = enabled
    }

    companion object {
        private fun activeHost(fragment: Fragment): MainActivity? {
            if (!fragment.isAdded || fragment.isHidden || !fragment.isResumed) return null
            val act = fragment.activity as? MainActivity ?: return null
            return if (act.currentFragment() === fragment) act else null
        }

        /**
         * Wires a [RecyclerView] inside [fragment] so scrolling down hides the top bar,
         * pill and FABs together, scrolling up restores them, end-of-list bounce is ignored,
         * and background hidden fragments can never perturb the active screen's chrome state.
         */
        fun attach(fragment: Fragment, recyclerView: RecyclerView) {
            recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    val host = activeHost(fragment) ?: return
                    val atTop = !rv.canScrollVertically(-1)
                    val atBottom = !rv.canScrollVertically(1)
                    if (dy != 0 || atTop || atBottom) {
                        host.onContentScrolled(dy = dy, atTop = atTop, atBottom = atBottom)
                    }
                }
            })
            recyclerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val host = activeHost(fragment) ?: return@addOnLayoutChangeListener
                if (!recyclerView.canScrollVertically(-1) || !recyclerView.canScrollVertically(1)) {
                    host.onContentScrolled(
                        dy = 0,
                        atTop = !recyclerView.canScrollVertically(-1),
                        atBottom = !recyclerView.canScrollVertically(1)
                    )
                }
            }
        }

        /**
         * Wires a [ScrollView] (`HomeFragment`, `SettingsFragment`) to the unified top/bottom auto-hide.
         */
        fun attach(fragment: Fragment, scrollView: ScrollView) {
            scrollView.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                val host = activeHost(fragment) ?: return@setOnScrollChangeListener
                val childH = scrollView.getChildAt(0)?.height ?: 0
                val availH = scrollView.height - scrollView.paddingTop - scrollView.paddingBottom
                val fills = childH <= availH
                val atTop = scrollY <= 4 || fills
                val atBottom = scrollY + availH >= childH - 4 || fills
                host.onContentScrolled(dy = scrollY - oldScrollY, atTop = atTop, atBottom = atBottom)
            }
            scrollView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val host = activeHost(fragment) ?: return@addOnLayoutChangeListener
                val childH = scrollView.getChildAt(0)?.height ?: 0
                val availH = scrollView.height - scrollView.paddingTop - scrollView.paddingBottom
                if (scrollView.scrollY <= 4 || childH <= availH ||
                    scrollView.scrollY + availH >= childH - 4
                ) {
                    host.onContentScrolled(
                        dy = 0,
                        atTop = scrollView.scrollY <= 4 || childH <= availH,
                        atBottom = scrollView.scrollY + availH >= childH - 4 || childH <= availH
                    )
                }
            }
        }
    }
}

