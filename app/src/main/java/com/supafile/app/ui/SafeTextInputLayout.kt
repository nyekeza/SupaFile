package com.supafile.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.google.android.material.textfield.TextInputLayout

/** Ensures Material's internal children use the layout parameters required by LinearLayout. */
class SafeTextInputLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.textInputStyle
) : TextInputLayout(context, attrs, defStyleAttr) {
    override fun addView(child: View, index: Int, params: ViewGroup.LayoutParams) {
        val safeParams = when (params) {
            is LinearLayout.LayoutParams -> params
            is ViewGroup.MarginLayoutParams -> LinearLayout.LayoutParams(params)
            else -> LinearLayout.LayoutParams(params)
        }
        super.addView(child, index, safeParams)
    }
}
