package com.supafile.app.util

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.util.TypedValue
import android.view.View
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.google.android.material.color.DynamicColors
import com.supafile.app.R
import java.util.concurrent.ConcurrentHashMap

/**
 * Applies System / Light / Pitch-Black Dark mode, syncs the persisted cold-start
 * splash theme (API 31+), and applies optional Material You dynamic colors.
 */
object ThemeHelper {

    internal fun nightModeFor(themeMode: Int): Int = when (themeMode) {
        1 -> AppCompatDelegate.MODE_NIGHT_NO
        2 -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    internal fun splashThemeResForMode(themeMode: Int): Int = when (themeMode) {
        1 -> R.style.Theme_Supafile_Splash_Light
        2 -> R.style.Theme_Supafile_Splash_Dark
        else -> 0
    }

    fun applyNightModeGlobal(prefs: AppPrefs) {
        val target = nightModeFor(prefs.themeMode)
        if (AppCompatDelegate.getDefaultNightMode() != target) {
            AppCompatDelegate.setDefaultNightMode(target)
        }
    }

    fun applyTheme(context: Context, prefs: AppPrefs) {
        applyNightModeGlobal(prefs)

        val activity = context as? Activity ?: return

        val useDynamic = prefs.dynamicColor &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            DynamicColors.isDynamicColorAvailable()
        if (useDynamic) {
            val night = isNight(context, prefs)
            val dynOverlayName = if (night) {
                "ThemeOverlay.Material3.DynamicColors.Dark"
            } else {
                "ThemeOverlay.Material3.DynamicColors.Light"
            }
            var dynStyleId = activity.resources.getIdentifier(
                dynOverlayName, "style", activity.packageName
            )
            if (dynStyleId == 0) {
                dynStyleId = activity.resources.getIdentifier(
                    dynOverlayName.replace('.', '_'), "style", activity.packageName
                )
            }
            if (dynStyleId != 0) {
                activity.theme.applyStyle(dynStyleId, true)
            }
            if (night) activity.theme.applyStyle(R.style.ThemeOverlay_Supafile_PitchBlack, true)
        }
    }

    /** Persists the cold-start splash background (Light, Dark, or System) on Android 12+. */
    fun syncSplashTheme(activity: Activity, prefs: AppPrefs) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                activity.splashScreen.setSplashScreenTheme(splashThemeResForMode(prefs.themeMode))
            }
        }
    }

    fun applySystemBars(activity: Activity, prefs: AppPrefs) {
        val night = isNight(activity, prefs)
        val controller = androidx.core.view.WindowCompat.getInsetsController(
            activity.window, activity.window.decorView
        )
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night
    }

    fun isNight(context: Context, prefs: AppPrefs): Boolean = when (prefs.themeMode) {
        1 -> false
        2 -> true
        else -> (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    private val attrCache = ConcurrentHashMap<String, Int>()

    fun resolveAttrId(context: Context, attrName: String): Int {
        val pkg = context.packageName
        val key = "$pkg:$attrName"
        attrCache[key]?.let { return it }
        var id = context.resources.getIdentifier(attrName, "attr", pkg)
        if (id == 0) {
            id = context.resources.getIdentifier(attrName, "attr", "android")
        }
        attrCache[key] = id
        return id
    }

    fun resolveColor(context: Context, attrName: String, fallback: Int = Color.GRAY): Int {
        return try {
            val attrId = resolveAttrId(context, attrName)
            if (attrId == 0) return fallback
            val tv = TypedValue()
            if (!context.theme.resolveAttribute(attrId, tv, true)) return fallback
            if (tv.resourceId != 0) {
                ContextCompat.getColor(context, tv.resourceId)
            } else {
                tv.data
            }
        } catch (t: Throwable) {
            fallback
        }
    }

    fun resolveColor(view: View, attrName: String, fallback: Int = Color.GRAY): Int =
        resolveColor(view.context, attrName, fallback)
}

