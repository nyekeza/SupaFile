package com.supafile.app.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import com.supafile.app.R

/**
 * Receives callbacks from Android's [PackageInstaller.Session] for `.xapk`, `.apks`,
 * and `.apkm` split-bundle installations and launches the system install confirmation
 * sheet seamlessly.
 */
class BundleInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirmIntent) }
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                val pkgLabel = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
                val msg = if (pkgLabel.isNotEmpty()) {
                    context.getString(R.string.apk_bundle_installed_pkg, pkgLabel)
                } else {
                    context.getString(R.string.apk_bundle_installed)
                }
                Toast.makeText(context.applicationContext, msg, Toast.LENGTH_SHORT).show()
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                // User tapped Cancel on the system install prompt — stay silent.
            }

            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    ?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.apk_invalid_package)
                Toast.makeText(context.applicationContext, detail, Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        const val ACTION_BUNDLE_INSTALL_STATUS = "com.supafile.app.ACTION_BUNDLE_INSTALL_STATUS"
    }
}

