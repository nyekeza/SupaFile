package com.supafile.app.ui

import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.supafile.app.R
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.PermissionHelper
import com.supafile.app.util.ThemeHelper

/** First-run welcome screen shown once before storage access is granted. */
class WelcomeActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private var leaving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPrefs(this)
        ThemeHelper.applyTheme(this, prefs)
        super.onCreate(savedInstanceState)
        ThemeHelper.syncSplashTheme(this, prefs)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_welcome)
        ThemeHelper.applySystemBars(this, prefs)

        applyInsets()

        findViewById<View>(R.id.btn_welcome_allow).setOnClickListener {
            PermissionHelper.requestStorageAccess(this)
        }
        findViewById<View>(R.id.btn_welcome_later).setOnClickListener {
            prefs.welcomeSeen = true
            leave(granted = false)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                prefs.welcomeSeen = true
                leave(granted = false)
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (!leaving && PermissionHelper.hasStorageAccess(this)) {
            prefs.welcomeSeen = true
            leave(granted = true)
        }
    }

    private fun applyInsets() {
        val scroll = findViewById<ScrollView>(R.id.scroll_welcome)
        val baseTop = scroll.paddingTop
        val baseBottom = scroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, baseTop + bars.top, v.paddingRight, baseBottom + bars.bottom)
            insets
        }
    }

    private fun leave(granted: Boolean) {
        if (leaving) return
        leaving = true
        if (granted) setResult(RESULT_OK)
        finish()
        overridePendingTransition(0, 0)
    }
}

