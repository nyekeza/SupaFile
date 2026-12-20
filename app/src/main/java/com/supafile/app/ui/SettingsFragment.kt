package com.supafile.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import android.widget.ScrollView
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.RecentSearches
import com.supafile.app.util.Notify
import com.supafile.app.util.ThemeHelper

private const val URL_SOURCE = "https://github.com/nyekeza/SupaFile"
private const val URL_SPONSOR = "https://github.com/sponsors/nyekeza"

/** Displays and updates the app’s user preferences. */
class SettingsFragment : Fragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val act = activity as? MainActivity ?: return
        val prefs = act.prefs

        val content = (view as? ViewGroup)?.getChildAt(0)
        if (content != null) {
            val baseBottom = content.paddingBottom
            ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
                val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottom + sys)
                insets
            }
            content.requestApplyInsets()
        }

        (view as? ScrollView)?.let { BottomChromeAutoHide.attach(this, it) }

        val groupTheme: MaterialButtonToggleGroup = view.findViewById(R.id.group_theme)
        groupTheme.check(
            when (prefs.themeMode) {
                1 -> R.id.btn_theme_light
                2 -> R.id.btn_theme_dark
                else -> R.id.btn_theme_system
            }
        )
        groupTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btn_theme_light -> 1
                R.id.btn_theme_dark -> 2
                else -> 0
            }
            if (mode == prefs.themeMode) return@addOnButtonCheckedListener
            prefs.themeMode = mode
            ThemeHelper.applyTheme(act, prefs)
            ThemeHelper.syncSplashTheme(act, prefs)
            act.recreate()
        }

        val switchDynamic: MaterialSwitch = view.findViewById(R.id.switch_dynamic)
        switchDynamic.isChecked = prefs.dynamicColor
        switchDynamic.setOnCheckedChangeListener { _, checked ->
            prefs.dynamicColor = checked
            ThemeHelper.applyTheme(act, prefs)
            act.recreate()
        }

        val switchExt: MaterialSwitch = view.findViewById(R.id.switch_extensions)
        switchExt.isChecked = prefs.showExtensions
        switchExt.setOnCheckedChangeListener { _, checked ->
            prefs.showExtensions = checked
            act.refreshCurrent()
        }

        val switchConfirm: MaterialSwitch = view.findViewById(R.id.switch_confirm_delete)
        switchConfirm.isChecked = prefs.confirmDelete
        switchConfirm.setOnCheckedChangeListener { _, checked ->
            prefs.confirmDelete = checked
        }

        val switchSearchHistory: MaterialSwitch = view.findViewById(R.id.switch_search_history)
        switchSearchHistory.isChecked = prefs.saveSearchHistory
        switchSearchHistory.setOnCheckedChangeListener { _, checked ->
            prefs.saveSearchHistory = checked
            if (!checked) RecentSearches.clear(requireContext())
        }

        view.findViewById<View>(R.id.row_settings_permissions)?.setOnClickListener {
            act.showWelcome()
        }

        view.findViewById<TextView>(R.id.text_about_version)?.let { tv ->
            val ver = runCatching {
                act.packageManager.getPackageInfo(act.packageName, 0).versionName
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (ver != null) tv.text = getString(R.string.settings_version_value, ver)
        }

        view.findViewById<View>(R.id.row_about_source)?.setOnClickListener {
            openLink(act, URL_SOURCE)
        }
        view.findViewById<View>(R.id.row_about_sponsor)?.setOnClickListener {
            openLink(act, URL_SPONSOR)
        }
    }

    private fun openLink(act: MainActivity, url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Notify.show(act, getString(R.string.settings_link_unavailable), error = true)
        }
    }
}

