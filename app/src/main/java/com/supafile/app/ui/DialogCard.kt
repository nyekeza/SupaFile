package com.supafile.app.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.supafile.app.R
import com.supafile.app.util.ThemeHelper

/**
 * Shared Material 3 modal card builder for confirmations, notices, single-choice lists,
 * text prompts, and custom dialog panels.
 */
object DialogCard {

    /** Compact floating card cap so dialogs never sprawl edge-to-edge. */
    private const val MAX_WIDTH_DP = 328
    private const val INVALID_NAME_CHARS = "/\\:*?\"<>|"

    // ------------------------------------------------------------------ shapes

    /** A question. The dangerous answer gets an error-tinted header badge & pill. */
    fun confirm(
        context: Context,
        title: String,
        body: String,
        action: String,
        details: String? = null,
        danger: Boolean = false,
        onCancel: (() -> Unit)? = null,
        onConfirm: () -> Unit
    ) {
        val activity = activityOf(context) ?: return
        val card = card(activity)
        card.setBadge(
            iconRes = if (danger) R.drawable.ic_delete else R.drawable.ic_info,
            danger = danger
        )
        card.setTitle(title)
        card.setBody(body)
        card.setDetails(details)
        var confirmed = false
        card.setCancel(activity.getString(R.string.action_cancel))
        card.setAction(action, danger) {
            confirmed = true
            card.dismiss()
            onConfirm()
        }
        if (onCancel != null) {
            card.dialog.setOnDismissListener { if (!confirmed) onCancel() }
        }
        card.show()
    }

    /** A statement with nothing to decide: one Close pill. */
    fun notice(context: Context, title: String, body: String, details: String? = null) {
        val activity = activityOf(context) ?: return
        val card = card(activity)
        card.setBadge(R.drawable.ic_info)
        card.setTitle(title)
        card.setBody(body)
        card.setDetails(details)
        card.setAction(activity.getString(R.string.action_close), danger = false) { card.dismiss() }
        card.show()
    }

    /**
     * A list of choices. [checked] puts a tick on the current one.
     */
    fun choose(
        context: Context,
        title: String,
        options: List<String>,
        checked: Int = -1,
        action: String? = null,
        onAction: (() -> Unit)? = null,
        onPick: (Int) -> Unit
    ) {
        if (options.isEmpty()) return
        val activity = activityOf(context) ?: return
        val card = card(activity)
        card.setBadge(R.drawable.ic_list)
        card.setTitle(title)
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val inflater = LayoutInflater.from(activity)
        options.forEachIndexed { index, label ->
            val row = inflater.inflate(R.layout.item_menu_row, rows, false)
            row.findViewById<TextView>(R.id.text_menu_row).text = label
            row.findViewById<View>(R.id.icon_menu_row).visibility = View.GONE
            row.findViewById<View>(R.id.icon_menu_check).visibility =
                if (index == checked) View.VISIBLE else View.GONE
            row.minimumHeight = (48 * activity.resources.displayMetrics.density).toInt()
            ViewCompat.setAccessibilityDelegate(row, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.RadioButton::class.java.name
                    info.isCheckable = true
                    info.isChecked = index == checked
                    info.text = label
                }
            })
            row.setOnClickListener {
                card.dismiss()
                onPick(index)
            }
            rows.addView(row)
        }
        card.setContent(rows, R.dimen.dialog_list_max_height)
        card.setCancel(activity.getString(R.string.action_cancel))
        if (action != null && onAction != null) {
            card.setAction(action, danger = false) {
                card.dismiss()
                onAction()
            }
        }
        card.show()
    }

    /** One field, one pill, with live invalid-character feedback & keyboard-friendly placement. */
    fun input(
        context: Context,
        title: String,
        hint: String,
        initial: String = "",
        action: String = context.getString(R.string.action_ok),
        numeric: Boolean = false,
        onValue: (String) -> Unit
    ) {
        val activity = activityOf(context) ?: return
        val card = card(activity, keyboardCard = true)
        card.setBadge(R.drawable.ic_edit)
        card.setTitle(title)

        val field = EditText(activity).apply {
            setText(initial)
            setSelection(initial.length)
            isSingleLine = true
            if (numeric) inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 15f
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(0, 0, 0, 0)
            background = null
        }
        val density = activity.resources.displayMetrics.density
        val radius = 14f * density
        val holder = SafeTextInputLayout(activity).apply {
            boxBackgroundMode =
                com.google.android.material.textfield.TextInputLayout.BOX_BACKGROUND_FILLED
            boxBackgroundColor = ThemeHelper.resolveColor(activity, "colorSurfaceContainerLow")
            boxStrokeWidth = 0
            boxStrokeWidthFocused = 0
            setBoxCornerRadii(radius, radius, radius, radius)
            this.hint = hint
            addView(
                field,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        card.setContent(holder, 0)

        fun validValue(): String? {
            val v = field.text?.toString()?.trim().orEmpty()
            if (v.isEmpty()) return null
            if (v.any { it in INVALID_NAME_CHARS } || v == "." || v == "..") return null
            return v
        }

        val pill = card.setAction(action, danger = false) {
            val value = validValue() ?: return@setAction
            card.dismiss()
            onValue(value)
        }
        card.setCancel(activity.getString(R.string.action_cancel))

        fun paint() {
            val raw = field.text?.toString()?.trim().orEmpty()
            val badChars = raw.isNotEmpty() && (raw.any { it in INVALID_NAME_CHARS } || raw == "." || raw == "..")
            holder.error = if (badChars) activity.getString(R.string.err_invalid_filename_chars) else null
            val ready = raw.isNotEmpty() && !badChars
            pill.isEnabled = ready
            pill.alpha = if (ready) 1f else 0.5f
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = paint()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        field.setOnEditorActionListener { _, _, _ ->
            val value = validValue()
            if (value != null) {
                card.dismiss()
                onValue(value)
                true
            } else {
                false
            }
        }
        paint()
        card.show()
        focusAndShowKeyboard(card.dialog, field, 0, initial.length)
    }

    /**
     * Reliably focuses [editText] and opens the soft keyboard once [dialog] has window focus,
     * while keeping the card centered in the remaining viewport above the IME.
     */
    fun focusAndShowKeyboard(
        dialog: Dialog,
        editText: EditText,
        selectStart: Int = -1,
        selectEnd: Int = -1
    ) {
        @Suppress("DEPRECATION")
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        fun triggerShow() {
            if (!dialog.isShowing) return
            editText.requestFocus()
            val len = editText.text?.length ?: 0
            if (selectStart >= 0 && selectEnd >= selectStart) {
                editText.setSelection(selectStart.coerceAtMost(len), selectEnd.coerceAtMost(len))
            }
            dialog.window?.let { win ->
                WindowCompat.getInsetsController(win, editText).show(WindowInsetsCompat.Type.ime())
            }
            val imm = editText.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
        }
        editText.requestFocus()
        if (editText.hasWindowFocus()) {
            editText.post { triggerShow() }
        } else {
            val listener = object : ViewTreeObserver.OnWindowFocusChangeListener {
                override fun onWindowFocusChanged(hasFocus: Boolean) {
                    if (hasFocus) {
                        if (editText.viewTreeObserver.isAlive) {
                            editText.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                        }
                        editText.post { triggerShow() }
                    }
                }
            }
            editText.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            editText.postDelayed({ triggerShow() }, 80L)
        }
    }

    /**
     * A monospace panel — checksums, change logs, previews — that scrolls inside
     * the middle slot while keeping the header and footer pinned.
     */
    fun panel(
        context: Context,
        title: String,
        body: String,
        action: String? = null,
        onAction: (() -> Unit)? = null
    ) {
        val activity = activityOf(context) ?: return
        val card = card(activity)
        card.setBadge(R.drawable.ic_doc)
        card.setTitle(title)
        val text = TextView(activity).apply {
            this.text = body
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(0, 0, 0, 0)
        }
        card.setContent(text, R.dimen.dialog_panel_max_height)
        if (action != null && onAction != null) {
            card.setCancel(activity.getString(R.string.action_close))
            card.setAction(action, danger = false) {
                card.dismiss()
                onAction()
            }
        } else {
            card.setAction(activity.getString(R.string.action_close), danger = false) {
                card.dismiss()
            }
        }
        card.show()
    }

    /** Blocking spinner, so a long job says what it is doing instead of freezing. */
    fun busy(context: Context, message: String): Dialog? {
        val activity = activityOf(context) ?: return null
        val card = card(activity)
        card.setBadge(null)
        card.setTitle(message)
        card.setCancelable(false)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val size = (22 * activity.resources.displayMetrics.density).toInt()
        row.addView(android.widget.ProgressBar(activity), LinearLayout.LayoutParams(size, size))
        card.setContent(row, 0)
        card.show()
        return card.dialog
    }

    /**
     * Shows a custom layout inside `dialog_frame.xml`.
     * Panels that own an internal scrollable body (`scroll_properties_body`,
     * `scroll_batch_body`, `scroll_clipboard_items`) keep their header & footer
     * pinned outside the scroll region instead of scrolling the whole card.
     */
    fun custom(
        context: Context,
        content: View,
        keyboardCard: Boolean = false
    ): Dialog? {
        val activity = activityOf(context) ?: return null
        val frame = LayoutInflater.from(activity).inflate(R.layout.dialog_frame, null)
        val slot = frame.findViewById<FrameLayout>(R.id.dialog_frame_slot)

        val innerPropsScroll = content.findViewById<View>(R.id.scroll_properties_body)
        val innerBatchScroll = content.findViewById<View>(R.id.scroll_batch_body)
        val innerClipScroll = content.findViewById<View>(R.id.scroll_clipboard_items)
        val managedInnerScroll = innerPropsScroll ?: innerBatchScroll

        if (managedInnerScroll != null || innerClipScroll != null) {
            slot.addView(
                content,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            managedInnerScroll?.post {
                val cap = (activity.resources.displayMetrics.heightPixels * 0.48f).toInt()
                if (managedInnerScroll.height > cap) {
                    managedInnerScroll.layoutParams = managedInnerScroll.layoutParams.apply {
                        height = cap
                    }
                }
            }
        } else {
            // Do not wrap a panel that already owns its scroll container.
            val scroll = if (content is android.widget.ScrollView) content else android.widget.ScrollView(activity).apply {
                addView(
                    content,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            slot.addView(
                scroll,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            scroll.post {
                val tallest = (activity.resources.displayMetrics.heightPixels * 0.80f).toInt()
                if (scroll.height > tallest) {
                    scroll.layoutParams = scroll.layoutParams.apply { height = tallest }
                }
            }
        }
        return showWindow(activity, frame, keyboardCard)
    }

    // ------------------------------------------------------------------ plumbing

    private class Card(
        val dialog: Dialog,
        private val badgeView: ImageView,
        private val titleView: TextView,
        private val bodyView: TextView,
        private val detailsView: TextView,
        private val slot: FrameLayout,
        private val cancelButton: MaterialButton,
        private val actionButton: MaterialButton,
        private val dangerButton: MaterialButton,
        private val root: View
    ) {

        fun setBadge(iconRes: Int?, danger: Boolean = false) {
            if (iconRes == null) {
                badgeView.visibility = View.GONE
                return
            }
            badgeView.visibility = View.VISIBLE
            badgeView.setImageResource(iconRes)
            badgeView.setBackgroundResource(
                if (danger) R.drawable.bg_dialog_header_badge_danger
                else R.drawable.bg_dialog_header_badge
            )
            val tintAttr = if (danger) "colorOnErrorContainer" else "colorOnSecondaryContainer"
            badgeView.imageTintList = ColorStateList.valueOf(
                ThemeHelper.resolveColor(root.context, tintAttr)
            )
        }

        fun setTitle(text: String) {
            titleView.text = text
            ViewCompat.setAccessibilityHeading(titleView, true)
            ViewCompat.setAccessibilityPaneTitle(root, text)
        }

        fun setBody(text: String?) {
            if (text.isNullOrBlank()) return
            bodyView.text = text
            bodyView.visibility = View.VISIBLE
        }

        fun setDetails(text: String?) {
            if (text.isNullOrBlank()) return
            detailsView.text = text
            detailsView.visibility = View.VISIBLE
        }

        fun setContent(view: View, maxHeightRes: Int) {
            slot.removeAllViews()
            slot.visibility = View.VISIBLE
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            if (maxHeightRes != 0) {
                val cap = root.resources.getDimensionPixelSize(maxHeightRes)
                val scroll = android.widget.ScrollView(root.context).apply { addView(view) }
                slot.addView(scroll, params)
                scroll.post {
                    if (scroll.height > cap) {
                        scroll.layoutParams = scroll.layoutParams.apply { height = cap }
                    }
                }
            } else {
                slot.addView(view, params)
            }
        }

        fun setCancel(label: String?) {
            if (label == null) {
                cancelButton.visibility = View.GONE
                return
            }
            cancelButton.text = label
            cancelButton.visibility = View.VISIBLE
            cancelButton.setOnClickListener { dialog.dismiss() }
        }

        fun setAction(label: String, danger: Boolean, onClick: () -> Unit): MaterialButton {
            actionButton.visibility = View.GONE
            dangerButton.visibility = View.GONE
            val target = if (danger) dangerButton else actionButton
            target.text = label
            target.visibility = View.VISIBLE
            target.setOnClickListener { onClick() }
            return target
        }

        fun setCancelable(allow: Boolean) {
            dialog.setCancelable(allow)
            dialog.setCanceledOnTouchOutside(allow)
        }

        fun dismiss() = dialog.dismiss()

        fun show() {
            val act = activityOf(dialog.context) ?: return
            if (act.isFinishing || act.isDestroyed) return
            // Keep the whole card inside the app window (split-screen/landscape included).
            val cfg = act.resources.configuration
            val density = act.resources.displayMetrics.density
            val windowHeight = if (cfg.screenHeightDp > 0) (cfg.screenHeightDp * density).toInt() else act.resources.displayMetrics.heightPixels
            root.findViewById<android.widget.ScrollView>(R.id.card_scroll)?.let { scroll ->
                scroll.post {
                    val cap = (windowHeight * 0.9f).toInt()
                    if (scroll.height > cap) {
                        scroll.layoutParams = scroll.layoutParams.apply { height = cap }
                    }
                }
            }
            dialog.show()
            animateCardEnter(root)
        }
    }

    private fun animateCardEnter(target: View) {
        val lift = 6f * target.resources.displayMetrics.density
        target.animate().cancel()
        target.alpha = 0f
        target.scaleX = 0.96f
        target.scaleY = 0.96f
        target.translationY = lift
        target.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setStartDelay(0L)
            .setDuration(150L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    private fun card(activity: Activity, keyboardCard: Boolean = false): Card {
        val root = LayoutInflater.from(activity).inflate(R.layout.dialog_card, null)
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setCancelable(true)
        sizeWindow(activity, dialog, keyboardCard)
        return Card(
            dialog = dialog,
            badgeView = root.findViewById(R.id.icon_card_badge),
            titleView = root.findViewById(R.id.text_card_title),
            bodyView = root.findViewById(R.id.text_card_body),
            detailsView = root.findViewById(R.id.text_card_details),
            slot = root.findViewById(R.id.block_card_content),
            cancelButton = root.findViewById(R.id.btn_card_cancel),
            actionButton = root.findViewById(R.id.btn_card_action),
            dangerButton = root.findViewById(R.id.btn_card_danger),
            root = root
        )
    }

    private fun showWindow(activity: Activity, content: View, keyboardCard: Boolean): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(content)
        dialog.setCanceledOnTouchOutside(true)
        sizeWindow(activity, dialog, keyboardCard)
        dialog.show()
        animateCardEnter(content)
        return dialog
    }

    /** Fit the current app window, including narrow split-screen windows. */
    private fun sizeWindow(activity: Activity, dialog: Dialog, keyboardCard: Boolean) {
        val window = dialog.window ?: return
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        val metrics = activity.resources.displayMetrics
        val attributes = window.attributes
        attributes.dimAmount = 0.58f
        attributes.gravity = Gravity.CENTER
        attributes.y = 0
        window.attributes = attributes
        if (keyboardCard) {
            @Suppress("DEPRECATION")
            window.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
        // Configuration width reflects the app window in split-screen and freeform modes.
        val configuredWidth = (activity.resources.configuration.screenWidthDp * metrics.density).toInt()
        val availableWidth = if (configuredWidth > 0) minOf(metrics.widthPixels, configuredWidth) else metrics.widthPixels
        val margin = (16 * metrics.density).toInt()
        val widest = (MAX_WIDTH_DP * metrics.density).toInt()
        val cardWidth = minOf(widest, (availableWidth - margin * 2).coerceAtLeast(1))
        window.setLayout(cardWidth, WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun activityOf(context: Context): Activity? {
        var cursor: Context = context
        while (cursor is ContextWrapper) {
            if (cursor is Activity) {
                return if (cursor.isFinishing || cursor.isDestroyed) null else cursor
            }
            cursor = cursor.baseContext
        }
        val act = cursor as? Activity ?: return null
        return if (act.isFinishing || act.isDestroyed) null else act
    }
}

