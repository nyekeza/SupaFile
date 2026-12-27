package com.supafile.app.ui

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import android.content.pm.PackageManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.supafile.app.R
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.PermissionHelper
import com.supafile.app.util.ThemeHelper

/**
 * Access screen with two modes, chosen by [EXTRA_MANDATORY]:
 *  - mandatory (first run): storage-only. Continue stays disabled until storage is
 *    granted; back exits the app without entering; other permissions are asked
 *    contextually later (SupaBeam / APK install) or can be managed here.
 *  - non-mandatory (Settings -> App permissions): full management page with all
 *    four toggles and no Continue gate; back just returns.
 */
class WelcomeActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private var syncing: Boolean = false
    private var mandatorySetup: Boolean = false
    private var chosenGoal: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPrefs(this)
        ThemeHelper.applyTheme(this, prefs)
        super.onCreate(savedInstanceState)
        ThemeHelper.syncSplashTheme(this, prefs)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_welcome)
        ThemeHelper.applySystemBars(this, prefs)

        applyInsets()

        val storage = findViewById<MaterialSwitch>(R.id.switch_storage)
        val notifications = findViewById<MaterialSwitch>(R.id.switch_notifications)
        val nearby = findViewById<MaterialSwitch>(R.id.switch_nearby)
        val install = findViewById<MaterialSwitch>(R.id.switch_install)
        val continueButton = findViewById<MaterialButton>(R.id.btn_welcome_continue)

        // First-run goal picker: choose what to do after granting storage.
        val goalAnalyzer = findViewById<MaterialButton>(R.id.btn_goal_analyzer)
        val goalBeam = findViewById<MaterialButton>(R.id.btn_goal_beam)
        val goalBrowse = findViewById<MaterialButton>(R.id.btn_goal_browse)
        val goalHint = findViewById<TextView>(R.id.text_welcome_goal_hint)
        val goalsById = mapOf(
            goalAnalyzer to "analyzer",
            goalBeam to "beam",
            goalBrowse to "browse"
        )
        fun pickGoal(goal: String?) {
            chosenGoal = goal
            for ((btn, key) in goalsById) btn.isChecked = key == goal
            goalHint.text = when (goal) {
                "analyzer" -> getString(R.string.welcome_goal_analyzer_sub)
                "beam" -> getString(R.string.welcome_goal_beam_sub)
                else -> getString(R.string.welcome_goal_browse_sub)
            }
        }
        for ((btn, key) in goalsById) {
            btn.isCheckable = true
            btn.setOnClickListener { pickGoal(if (btn.isChecked) key else null) }
        }
        if (prefs.firstRunGoal.isNotEmpty()) {
            val stored = prefs.firstRunGoal
            pickGoal(stored)
            goalsById.entries.firstOrNull { it.value == stored }?.key?.isChecked = true
        }

        storage.setOnCheckedChangeListener { _, _ ->
            if (syncing) return@setOnCheckedChangeListener
            PermissionHelper.requestStorageAccess(this)
        }
        notifications.setOnCheckedChangeListener { _, checked ->
            if (syncing) return@setOnCheckedChangeListener
            if (checked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    PermissionHelper.requestSingle(
                        this,
                        android.Manifest.permission.POST_NOTIFICATIONS
                    )
                }
            } else {
                PermissionHelper.openAppNotificationsSettings(this)
            }
        }
        nearby.setOnCheckedChangeListener { _, checked ->
            if (syncing) return@setOnCheckedChangeListener
            if (checked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    PermissionHelper.requestSingle(
                        this,
                        android.Manifest.permission.NEARBY_WIFI_DEVICES
                    )
                } else {
                    PermissionHelper.requestSingle(
                        this,
                        android.Manifest.permission.ACCESS_FINE_LOCATION
                    )
                }
            } else {
                PermissionHelper.openAppDetailsSettings(this)
            }
        }
        install.setOnCheckedChangeListener { _, _ ->
            if (syncing) return@setOnCheckedChangeListener
            PermissionHelper.openInstallUnknownAppsSettings(this)
        }

        // Whole row toggles the switch (except direct switch taps)
        findViewById<View>(R.id.row_storage).setOnClickListener { storage.performClick() }
        findViewById<View>(R.id.row_notifications).setOnClickListener { notifications.performClick() }
        findViewById<View>(R.id.row_nearby).setOnClickListener { nearby.performClick() }
        findViewById<View>(R.id.row_install).setOnClickListener { install.performClick() }

        continueButton.setOnClickListener {
            if (!PermissionHelper.hasStorageAccess(this)) return@setOnClickListener
            prefs.welcomeSeen = true
            prefs.firstRunGoal = chosenGoal ?: ""
            setResult(RESULT_OK)
            finish()
            overridePendingTransition(0, 0)
        }

        val mandatory = intent?.getBooleanExtra(EXTRA_MANDATORY, false) == true
        mandatorySetup = mandatory
        applyMode(mandatory, continueButton)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (mandatory) {
                    finishAffinity()
                } else {
                    finish()
                }
            }
        })

        syncSwitches()
        updateContinue()
        maybeAutoComplete()
    }

    override fun onResume() {
        super.onResume()
        syncSwitches()
        updateContinue()
        // Storage granted in Settings -> straight into the app, no extra tap.
        maybeAutoComplete()
    }

    @Deprecated("Activity API for result delivery; still the simplest single-permission ladder here")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PermissionHelper.REQ_ALL && permissions.size == 1) {
            val permission = permissions[0]
            val granted = grantResults.getOrNull(0) == PackageManager.PERMISSION_GRANTED
            // Permanently denied → open the matching system page instead of a dead dialog.
            if (!granted && !shouldShowRequestPermissionRationale(permission)) {
                when (permission) {
                    android.Manifest.permission.POST_NOTIFICATIONS ->
                        PermissionHelper.openAppNotificationsSettings(this)
                    else -> PermissionHelper.openAppDetailsSettings(this)
                }
            }
        }
        syncSwitches()
        updateContinue()
        maybeAutoComplete()
    }

    /** Once storage is granted on the mandatory first-run screen, enter the app. */
    private fun maybeAutoComplete() {
        if (!mandatorySetup) return
        if (!PermissionHelper.hasStorageAccess(this)) return
        if (chosenGoal == null && prefs.firstRunGoal.isEmpty()) return // fresh first run: let the picker be answered
        prefs.welcomeSeen = true
        prefs.firstRunGoal = chosenGoal ?: prefs.firstRunGoal
        setResult(RESULT_OK)
        finish()
        overridePendingTransition(0, 0)
    }

    /** Re-read system truth; never trust the switch positions. */
    private fun syncSwitches() {
        val storage = findViewById<MaterialSwitch>(R.id.switch_storage)
        val notifications = findViewById<MaterialSwitch>(R.id.switch_notifications)
        val nearby = findViewById<MaterialSwitch>(R.id.switch_nearby)
        val install = findViewById<MaterialSwitch>(R.id.switch_install)
        syncing = true
        storage.isChecked = PermissionHelper.hasStorageAccess(this)
        notifications.isChecked = PermissionHelper.notificationsGranted(this)
        nearby.isChecked = PermissionHelper.nearbyDevicesGranted(this)
        install.isChecked = PermissionHelper.installUnknownAppsGranted(this)
        syncing = false
    }

    /** Switches the layout between the first-run storage-only screen and the full
     *  management page opened from Settings -> App permissions. */
    private fun applyMode(mandatory: Boolean, continueButton: MaterialButton) {
        val title = findViewById<TextView>(R.id.text_welcome_title)
        val body = findViewById<TextView>(R.id.text_welcome_body)
        val caption = findViewById<TextView>(R.id.text_welcome_caption)
        val goals = findViewById<View>(R.id.welcome_goals)
        val goalHint = findViewById<View>(R.id.text_welcome_goal_hint)
        if (mandatory) {
            findViewById<View>(R.id.row_notifications).visibility = View.GONE
            findViewById<View>(R.id.row_nearby).visibility = View.GONE
            findViewById<View>(R.id.row_install).visibility = View.GONE
            goals.visibility = View.VISIBLE
            goalHint.visibility = View.VISIBLE
        } else {
            title.setText(R.string.settings_permissions_title)
            body.setText(R.string.settings_permissions_caption)
            caption.visibility = View.GONE
            continueButton.visibility = View.GONE
            goals.visibility = View.GONE
            goalHint.visibility = View.GONE
        }
    }

    private fun updateContinue() {
        val continueButton = findViewById<MaterialButton>(R.id.btn_welcome_continue)
        val hint = findViewById<TextView>(R.id.text_welcome_hint)
        // Storage is the one hard requirement in the first-run gate.
        val storage = PermissionHelper.hasStorageAccess(this)
        continueButton.isEnabled = storage
        continueButton.alpha = if (storage) 1f else 0.5f
        hint.visibility = if (storage || continueButton.visibility != View.VISIBLE) {
            View.GONE
        } else {
            View.VISIBLE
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

    companion object {
        const val EXTRA_MANDATORY = "extra_mandatory_setup"
    }
}
