package com.supafile.app.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.DocumentTools
import com.supafile.app.engine.DropBasket
import com.supafile.app.engine.FileOps
import com.supafile.app.engine.ReadingHub
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.FileIcons
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper
import kotlin.math.roundToInt

/**
 * Bottom sheet for the Drop Basket: lets users inspect staged files and
 * Beam, Vault, ZIP, or Share the entire batch in one tap.
 */
object DropBasketSheet {

    fun show(activity: MainActivity) {
        val initial = DropBasket.items(activity)
        if (initial.isEmpty()) return

        val density = activity.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).roundToInt()

        val colorSurface = ThemeHelper.resolveColor(activity, "colorSurface")
        val colorSurfaceHigh = ThemeHelper.resolveColor(activity, "colorSurfaceContainerHigh")
        val colorOnSurface = ThemeHelper.resolveColor(activity, "colorOnSurface")
        val colorMuted = ThemeHelper.resolveColor(activity, "colorOnSurfaceVariant")
        val colorPrimaryContainer = ThemeHelper.resolveColor(activity, "colorPrimaryContainer")
        val colorOnPrimaryContainer = ThemeHelper.resolveColor(activity, "colorOnPrimaryContainer")

        val dialog = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(10f), dp(16f), dp(20f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dp(24f).toFloat(), dp(24f).toFloat(),
                    dp(24f).toFloat(), dp(24f).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setColor(colorSurface)
            }
        }

        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(99f).toFloat()
                setColor(colorMuted and 0x55FFFFFF)
            }
        }
        root.addView(
            handle,
            LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12f)
            }
        )

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badgeIcon = ImageView(activity).apply {
            setImageResource(R.drawable.ic_basket)
            imageTintList = ColorStateList.valueOf(colorOnPrimaryContainer)
            background = GradientDrawable().apply {
                cornerRadius = dp(12f).toFloat()
                setColor(colorPrimaryContainer)
            }
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        }
        header.addView(badgeIcon, LinearLayout.LayoutParams(dp(38f), dp(38f)))

        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), 0, dp(8f), 0)
        }
        val titleText = TextView(activity).apply {
            text = activity.getString(R.string.basket_title)
            setTextColor(colorOnSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val subText = TextView(activity).apply {
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        titleCol.addView(titleText)
        titleCol.addView(subText)
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val outlinedAttr = ThemeHelper.resolveAttrId(activity, "materialButtonOutlinedStyle")
        val clearBtn = MaterialButton(activity, null, outlinedAttr).apply {
            text = activity.getString(R.string.action_clear_basket)
            isAllCaps = false
            insetTop = 0
            insetBottom = 0
            minHeight = dp(34f)
            minimumHeight = dp(34f)
            setPadding(dp(12f), 0, dp(12f), 0)
            setOnClickListener {
                DropBasket.clear(activity)
                dialog.dismiss()
                Notify.show(activity, activity.getString(R.string.msg_basket_cleared), iconRes = R.drawable.ic_basket)
            }
        }
        header.addView(clearBtn)
        root.addView(header)

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14f), 0, dp(10f))
        }

        val filledAttr = ThemeHelper.resolveAttrId(activity, "materialButtonStyle")
        val tonalAttr = ThemeHelper.resolveAttrId(activity, "materialButtonTonalStyle")

        fun makeActionBtn(label: String, iconRes: Int, primary: Boolean, onClick: (List<FileItem>) -> Unit): MaterialButton =
            MaterialButton(activity, null, if (primary) filledAttr else tonalAttr).apply {
                text = label
                isAllCaps = false
                setIconResource(iconRes)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_TOP
                iconPadding = dp(4f)
                iconSize = dp(20f)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                insetTop = 0
                insetBottom = 0
                setPadding(dp(6f), dp(8f), dp(6f), dp(8f))
                setOnClickListener {
                    val cur = DropBasket.items(activity)
                    dialog.dismiss()
                    if (cur.isNotEmpty()) onClick(cur)
                }
            }

        val actionButtons = listOf(
            makeActionBtn(activity.getString(R.string.action_beam_all), R.drawable.ic_supabeam, true) { cur ->
                WifiTransferSheet.show(activity, cur)
            },
            makeActionBtn(activity.getString(R.string.action_vault_all), R.drawable.ic_shield, false) { cur ->
                activity.moveSelectionToVault(cur)
            },
            makeActionBtn(activity.getString(R.string.action_create_archive), R.drawable.ic_file_zip, false) { cur ->
                DocumentToolsUi.showMakeSmallerDialog(activity, cur, archiveOnly = true)
            },
            makeActionBtn(activity.getString(R.string.action_make_smaller_all), R.drawable.ic_shrink, false) { cur ->
                DocumentToolsUi.showMakeSmallerDialog(activity, cur)
            },
            makeActionBtn(activity.getString(R.string.action_share), R.drawable.ic_share, false) { cur ->
                FileOps.share(activity, cur)
            }
        )
        actionButtons.forEachIndexed { idx, btn ->
            actionsRow.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6f)
                }
            )
        }
        root.addView(actionsRow)

        val pdfBasketBtn = MaterialButton(activity, null, tonalAttr).apply {
            isAllCaps = false
            setIconResource(R.drawable.ic_file_pdf)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = dp(8f)
            iconSize = dp(18f)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            insetTop = 0
            insetBottom = 0
            minHeight = dp(40f)
            minimumHeight = dp(40f)
            visibility = View.GONE
            setOnClickListener {
                val cur = DropBasket.items(activity)
                dialog.dismiss()
                if (cur.isNotEmpty()) {
                    val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    DocumentToolsUi.showImagesToPdfDialog(activity, cur, destDirOverride = downloads)
                }
            }
        }
        root.addView(
            pdfBasketBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10f)
            }
        )

        val maxListHeight = (activity.resources.displayMetrics.heightPixels * 0.45f).roundToInt()
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxListHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }
        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listCol)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val thumbPx = dp(38f)
        fun renderList() {
            val cur = DropBasket.items(activity)
            if (cur.isEmpty()) {
                dialog.dismiss()
                return
            }
            val totalBytes = cur.sumOf { if (it.isDirectory) 0L else it.size }
            subText.text = "${cur.size} item(s) · ${FileUtils.formatSize(totalBytes)}"
            if (DocumentTools.canBuildPdfFromSelection(cur)) {
                val anyPdf = cur.any { DocumentTools.isPdfFile(it) }
                pdfBasketBtn.text = activity.getString(
                    if (anyPdf) R.string.action_basket_combine_pdf else R.string.action_basket_save_pdf,
                    cur.size
                )
                pdfBasketBtn.visibility = View.VISIBLE
            } else {
                pdfBasketBtn.visibility = View.GONE
            }
            listCol.removeAllViews()

            val imageSiblings = cur.filter { !it.isDirectory && FileUtils.categoryOf(it) == Category.IMAGES }
            for (item in cur) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10f), dp(8f), dp(6f), dp(8f))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(14f).toFloat()
                        setColor(colorSurfaceHigh)
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        activity.onFileClicked(
                            item,
                            if (FileUtils.categoryOf(item) == Category.IMAGES) imageSiblings else null
                        )
                    }
                }
                val cat = FileUtils.categoryOf(item)
                val icon = ImageView(activity).apply {
                    scaleType = if (cat == Category.IMAGES || cat == Category.VIDEOS) {
                        ImageView.ScaleType.CENTER_CROP
                    } else {
                        ImageView.ScaleType.FIT_CENTER
                    }
                    setImageResource(FileIcons.iconFor(item))
                }
                if (cat == Category.IMAGES) {
                    ThumbLoader.load(icon, item.path, thumbPx)
                } else if (cat == Category.VIDEOS) {
                    ThumbLoader.loadVideo(icon, item.path, thumbPx)
                }
                row.addView(icon, LinearLayout.LayoutParams(thumbPx, thumbPx))

                val textBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10f), 0, dp(6f), 0)
                }
                val nameTv = TextView(activity).apply {
                    text = item.name
                    setTextColor(colorOnSurface)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                }
                val metaTv = TextView(activity).apply {
                    val origin = ReadingHub.sourceBadge(item.path)
                    text = if (item.isDirectory) origin else "${item.formattedSize()} · $origin"
                    setTextColor(colorMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                textBox.addView(nameTv)
                textBox.addView(metaTv)
                row.addView(textBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                val removeBtn = ImageButton(activity).apply {
                    setImageResource(R.drawable.ic_close)
                    imageTintList = ColorStateList.valueOf(colorMuted)
                    setBackgroundResource(android.R.color.transparent)
                    contentDescription = activity.getString(R.string.action_remove_from_basket)
                    setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                    setOnClickListener {
                        DropBasket.remove(activity, item.path)
                        renderList()
                    }
                }
                row.addView(removeBtn, LinearLayout.LayoutParams(dp(36f), dp(36f)))

                listCol.addView(
                    row,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(6f)
                    }
                )
            }
        }

        renderList()
        dialog.setContentView(root)
        SheetChrome.clearNavigationBar(root)
        dialog.show()
    }
}

