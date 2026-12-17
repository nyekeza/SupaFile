package com.supafile.app.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.supafile.app.R
import com.supafile.app.model.FileUtils
import com.supafile.app.util.ThemeHelper
import java.io.File

/**
 * Renders the scrollable storage-volume + folder + archive breadcrumb bar in [BrowseFragment].
 */
internal object BrowseBreadcrumbs {

    private data class CrumbEntry(
        val label: String,
        val iconRes: Int,
        val showLock: Boolean = false,
        val clickableWhenActive: Boolean = false,
        val onLongTap: (() -> Unit)? = null,
        val onTap: () -> Unit
    )

    fun render(
        rootView: View?,
        lastRenderedPathKey: String,
        hideBar: Boolean,
        currentDir: File,
        archiveFile: File?,
        archivePrefix: String,
        lockedSet: Set<String>,
        onDirectoryTap: (File) -> Unit,
        onArchivePrefixTap: (String) -> Unit,
        onVolumeSwitchTap: (() -> Unit)? = null
    ): String {
        val root = rootView ?: return lastRenderedPathKey
        val pathRow = root.findViewById<View>(R.id.path_row)
        val scroll = root.findViewById<HorizontalScrollView>(R.id.path_scroll) ?: return lastRenderedPathKey
        val bar = root.findViewById<LinearLayout>(R.id.path_bar) ?: return lastRenderedPathKey

        if (hideBar) {
            bar.removeAllViews()
            scroll.visibility = View.GONE
            pathRow?.visibility = View.GONE
            return "__hidden__"
        }

        pathRow?.visibility = View.VISIBLE
        val roots = FileUtils.storageRoots()
        val canSwitchVolume = roots.size > 1 && onVolumeSwitchTap != null
        val curClean = currentDir.absolutePath.trimEnd('/')
        val insideLockedTree = lockedSet.any { curClean == it || curClean.startsWith("$it/") }
        val pathKey = "${currentDir.absolutePath}|${archiveFile?.absolutePath.orEmpty()}|$archivePrefix|${lockedSet.hashCode()}|${roots.size}"
        if (pathKey == lastRenderedPathKey && scroll.visibility == View.VISIBLE && bar.childCount > 0) {
            return lastRenderedPathKey
        }

        bar.removeAllViews()
        scroll.visibility = View.VISIBLE
        val ctx = root.context
        val density = ctx.resources.displayMetrics.density
        val matchedVol = roots.firstOrNull { vol ->
            val vr = vol.path.trimEnd('/')
            curClean == vr || curClean.startsWith("$vr/")
        }
        val rootDir = matchedVol?.let { File(it.path) } ?: FileUtils.internalRoot()
        val chain = mutableListOf<File>()
        var f: File? = currentDir
        while (f != null && f.absolutePath.trimEnd('/') != rootDir.absolutePath.trimEnd('/')) {
            chain.add(0, f)
            f = f.parentFile
        }
        val underMatchedRoot = f != null
        val crumbs = if (underMatchedRoot) listOf(rootDir) + chain else chain

        val onSurface = ThemeHelper.resolveColor(bar, "colorOnSurface", 0xFFECE6F0.toInt())
        val variant = ThemeHelper.resolveColor(bar, "colorOnSurfaceVariant", 0xFFB3AEB6.toInt())
        val primary = ThemeHelper.resolveColor(bar, "colorPrimary", onSurface)
        val rippleAttr = ThemeHelper.resolveAttrId(ctx, "selectableItemBackgroundBorderless")
        var rippleResId = 0
        if (rippleAttr != 0) {
            val tv = TypedValue()
            if (ctx.theme.resolveAttribute(rippleAttr, tv, true)) {
                rippleResId = tv.resourceId
            }
        }
        val activeTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        val entries = ArrayList<CrumbEntry>()
        val isAtStorageRoot = underMatchedRoot && crumbs.size == 1 && archiveFile == null
        crumbs.forEachIndexed { i, dir ->
            val isRootCrumb = underMatchedRoot && i == 0
            val baseLabel = when {
                isRootCrumb && matchedVol?.isRemovable == true -> matchedVol.label
                isRootCrumb -> ctx.getString(R.string.label_internal_storage)
                else -> FileUtils.displayName(dir)
            }
            val label = if (isRootCrumb && canSwitchVolume) "$baseLabel ▾" else baseLabel
            val icon = when {
                i == 0 && matchedVol?.isRemovable == true -> R.drawable.ic_usb
                i == 0 -> R.drawable.ic_folder
                else -> 0
            }
            val dirClean = dir.absolutePath.trimEnd('/')
            val isThisLocked = lockedSet.contains(dirClean) ||
                (archiveFile == null && insideLockedTree && i == crumbs.lastIndex && i > 0)
            entries.add(
                CrumbEntry(
                    label = label,
                    iconRes = icon,
                    showLock = isThisLocked,
                    clickableWhenActive = isRootCrumb && canSwitchVolume,
                    onLongTap = if (isRootCrumb && canSwitchVolume) onVolumeSwitchTap else null
                ) {
                    if (isRootCrumb && isAtStorageRoot && canSwitchVolume) {
                        onVolumeSwitchTap?.invoke()
                    } else {
                        onDirectoryTap(dir)
                    }
                }
            )
        }

        if (archiveFile != null) {
            entries.add(CrumbEntry(archiveFile.name, R.drawable.ic_archive) {
                if (archivePrefix.isNotEmpty()) {
                    onArchivePrefixTap("")
                }
            })
            if (archivePrefix.isNotEmpty()) {
                val segs = archivePrefix.trimEnd('/').split('/').filter { it.isNotEmpty() }
                var built = ""
                for (seg in segs) {
                    built += "$seg/"
                    val targetPrefix = built
                    entries.add(CrumbEntry(seg, 0) {
                        if (archivePrefix != targetPrefix) {
                            onArchivePrefixTap(targetPrefix)
                        }
                    })
                }
            }
        }

        val padHPx = (6 * density).toInt()
        val sepPadPx = (3 * density).toInt()
        val iconPx = (18 * density).toInt()
        val lockPx = (14 * density).toInt()
        val iconGapPx = (6 * density).toInt()
        val lockGapPx = (4 * density).toInt()

        entries.forEachIndexed { i, entry ->
            val last = i == entries.lastIndex
            if (i > 0) {
                bar.addView(TextView(ctx).apply {
                    text = "›"
                    textSize = 14f
                    setTextColor(variant)
                    alpha = 0.65f
                    setPadding(sepPadPx, 0, sepPadPx, 0)
                })
            }
            val fgColor = if (last) onSurface else variant
            val tappable = !last || entry.clickableWhenActive
            val crumbBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padHPx, 0, padHPx, 0)
                if (tappable) {
                    if (rippleResId != 0) setBackgroundResource(rippleResId)
                    setOnClickListener { entry.onTap() }
                }
                entry.onLongTap?.let { longAction ->
                    setOnLongClickListener {
                        longAction()
                        true
                    }
                }
            }
            if (entry.iconRes != 0) {
                val iconView = ImageView(ctx).apply {
                    setImageResource(entry.iconRes)
                    imageTintList = ColorStateList.valueOf(fgColor)
                }
                crumbBox.addView(
                    iconView,
                    LinearLayout.LayoutParams(iconPx, iconPx).apply {
                        marginEnd = iconGapPx
                    }
                )
            }
            if (entry.showLock) {
                val lockView = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_visibility_off)
                    imageTintList = ColorStateList.valueOf(if (last) primary else variant)
                }
                crumbBox.addView(
                    lockView,
                    LinearLayout.LayoutParams(lockPx, lockPx).apply {
                        marginEnd = lockGapPx
                    }
                )
            }
            val crumbTv = TextView(ctx).apply {
                text = entry.label
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                setTextColor(fgColor)
                if (last) {
                    typeface = activeTypeface
                }
            }
            crumbBox.addView(
                crumbTv,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            bar.addView(
                crumbBox,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        scroll.post { scroll.smoothScrollTo(bar.width, 0) }
        return pathKey
    }
}

