package com.supafile.app

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.supafile.app.engine.Archives
import com.supafile.app.engine.Repo
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.CrashHandler
import com.supafile.app.util.ExternalOpen
import com.supafile.app.util.PermissionHelper
import com.supafile.app.util.ThemeHelper

/**
 * Ultra-fast process bootstrap:
 *  - Applies global night mode before Activity creation (prevents cold-start recreate)
 *  - Warms SQLite & Home category summaries on a background core in parallel with UI inflation
 *  - Defers transient preview-cache cleanup well past the launch window
 */
class SupaFileApp : Application() {
    companion object {
        @Volatile internal var thumbLoaderInitialized = false
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (thumbLoaderInitialized && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            com.supafile.app.ui.ThumbLoader.trimMemory()
        }
    }

    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)

        val prefs = AppPrefs(this)
        ThemeHelper.applyNightModeGlobal(prefs)
        // Warm in-memory pinned/locked sets while SharedPreferences is hot
        prefs.pinnedFolders()
        prefs.lockedFoldersSet()

        val app = this
        AppExecutors.io {
            runCatching { com.supafile.app.engine.VaultManager.wipeSessionTempFiles(app) }
            if (PermissionHelper.hasStorageAccess(app)) {
                runCatching { Repo.categorySummaries(app) }
                runCatching { com.supafile.app.ui.BrowseFragment.prewarmPinnedFolders(app) }
                runCatching { com.supafile.app.ui.BrowseFragment.prewarmStorageRoot(app) }
                runCatching { Repo.warmCategoriesAsync(app) }
            }
        }

        Handler(Looper.getMainLooper()).postDelayed({
            val root = app.cacheDir
            AppExecutors.index {
                com.supafile.app.model.FileUtils.refreshStorageVolumes(this@SupaFileApp)
                com.supafile.app.ui.AppsFragment.prewarm(this@SupaFileApp)
                Archives.clearPreviewCache(root)
                ExternalOpen.pruneStaleCache(root)
                com.supafile.app.ui.ThumbLoader.pruneDiskCache(root)
            }
        }, 4000L)
    }
}

