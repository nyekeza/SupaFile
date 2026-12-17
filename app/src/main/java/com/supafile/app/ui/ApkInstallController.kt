package com.supafile.app.ui

import android.app.PendingIntent
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.FileProvider
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.model.FileItem
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.BundleInstallReceiver
import com.supafile.app.util.Notify
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Direct 1-tap installer for both standard `.apk` packages and split app bundles
 * (`.xapk`, `.apks`, `.apkm`) — including automatic OBB expansion extraction and
 * CPU ABI split selection via Android's native [PackageInstaller.Session].
 */
class ApkInstallController(private val activity: MainActivity) {

    private var pendingInstallFile: File? = null

    fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activity.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun onUnknownSourcesResult(externalCloseOnBack: Boolean) {
        val target = pendingInstallFile
        pendingInstallFile = null
        if (target != null && target.exists() && canInstallPackages()) {
            dispatchInstall(target, externalCloseOnBack)
            return
        }
        if (externalCloseOnBack) {
            activity.closeExternalSession()
        }
    }

    fun installApkFile(
        apkOrBundleFile: File,
        launcher: ActivityResultLauncher<Intent>,
        externalCloseOnBack: Boolean = false
    ) {
        if (!apkOrBundleFile.exists() || apkOrBundleFile.isDirectory) {
            Notify.show(activity, activity.getString(R.string.msg_file_not_found), error = true)
            if (externalCloseOnBack) activity.closeExternalSession()
            return
        }
        if (!canInstallPackages()) {
            pendingInstallFile = apkOrBundleFile
            Notify.show(
                context = activity,
                message = activity.getString(R.string.apk_grant_install_prompt),
                error = false,
                topCentered = true,
                iconRes = R.drawable.ic_file_apk
            )
            val perAppIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            val fallbackIntent = Intent(Settings.ACTION_SECURITY_SETTINGS)
            try {
                launcher.launch(perAppIntent)
            } catch (_: Throwable) {
                runCatching { launcher.launch(fallbackIntent) }
            }
            return
        }
        dispatchInstall(apkOrBundleFile, externalCloseOnBack)
    }

    private fun dispatchInstall(file: File, externalCloseOnBack: Boolean) {
        val ext = FileItem.extensionOf(file.name)
        if (ext in BUNDLE_EXTENSIONS) {
            installAppBundle(file, externalCloseOnBack)
        } else {
            launchSystemApkInstaller(file)
            if (externalCloseOnBack) {
                activity.closeExternalSession()
            }
        }
    }

    private fun launchSystemApkInstaller(apkFile: File) {
        val uri = try {
            FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
        } catch (_: Throwable) {
            Notify.show(activity, activity.getString(R.string.apk_installer_unavailable), error = true)
            return
        }
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val sysInstaller = activity.packageManager.queryIntentActivities(installIntent, 0)
            .firstOrNull { it.activityInfo?.packageName != activity.packageName }
        if (sysInstaller?.activityInfo != null) {
            installIntent.setClassName(
                sysInstaller.activityInfo.packageName,
                sysInstaller.activityInfo.name
            )
        }
        try {
            activity.startActivity(installIntent)
        } catch (_: Throwable) {
            @Suppress("DEPRECATION")
            val legacyIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = uri
                clipData = ClipData.newRawUri("", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                activity.startActivity(legacyIntent)
            } catch (_: Throwable) {
                Notify.show(activity, activity.getString(R.string.apk_installer_unavailable), error = true)
            }
        }
    }

    private fun installAppBundle(bundleFile: File, externalCloseOnBack: Boolean) {
        val appCtx = activity.applicationContext
        val task = activity.startTask(
            title = activity.getString(R.string.apk_preparing_bundle, bundleFile.name),
            iconRes = R.drawable.ic_file_apk,
            indeterminate = false
        )

        AppExecutors.io {
            var session: PackageInstaller.Session? = null
            try {
                ZipFile(bundleFile).use { zip ->
                    val allEntries = zip.entries().asSequence()
                        .filter { !it.isDirectory && !it.name.startsWith("__MACOSX") }
                        .toList()

                    val apkEntries = selectCompatibleApkEntries(
                        allEntries.filter { it.name.lowercase(Locale.ROOT).endsWith(".apk") }
                    )
                    if (apkEntries.isEmpty()) {
                        task.finish()
                        activity.runOnUiThread {
                            Notify.show(activity, activity.getString(R.string.apk_invalid_package), error = true)
                            if (externalCloseOnBack) activity.closeExternalSession()
                        }
                        return@io
                    }

                    val obbEntries = allEntries.filter { it.name.lowercase(Locale.ROOT).endsWith(".obb") }
                    val totalBytes = (apkEntries.sumOf { it.size.coerceAtLeast(0L) } +
                        obbEntries.sumOf { it.size.coerceAtLeast(0L) }).coerceAtLeast(1L)
                    var processedBytes = 0L
                    val buf = ByteArray(64 * 1024)

                    // 1. Extract any Android/obb/<pkg>/*.obb expansion files automatically
                    if (obbEntries.isNotEmpty()) {
                        val extRoot = Environment.getExternalStorageDirectory()
                        for (obb in obbEntries) {
                            if (task.cancelled.get()) {
                                task.finish()
                                return@io
                            }
                            val norm = obb.name.replace('\\', '/').trimStart('/')
                            val relObb = when {
                                norm.startsWith("Android/obb/", ignoreCase = true) -> norm
                                else -> "Android/obb/$norm"
                            }
                            val outObb = File(extRoot, relObb)
                            outObb.parentFile?.mkdirs()
                            BufferedInputStream(zip.getInputStream(obb), 64 * 1024).use { ins ->
                                BufferedOutputStream(FileOutputStream(outObb), 64 * 1024).use { out ->
                                    while (true) {
                                        if (task.cancelled.get()) break
                                        val n = ins.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                        processedBytes += n
                                        val pct = ((processedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                        task.update(pct, outObb.name)
                                    }
                                }
                            }
                        }
                    }

                    if (task.cancelled.get()) {
                        task.finish()
                        return@io
                    }

                    // 2. Stream all split / base APKs directly into a PackageInstaller Session
                    val installer = appCtx.packageManager.packageInstaller
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    val totalApkSize = apkEntries.sumOf { it.size.coerceAtLeast(0L) }
                    if (totalApkSize > 0L) {
                        params.setSize(totalApkSize)
                    }

                    val sessionId = installer.createSession(params)
                    val opened = installer.openSession(sessionId)
                    session = opened

                    apkEntries.forEachIndexed { idx, entry ->
                        if (task.cancelled.get()) {
                            opened.abandon()
                            task.finish()
                            return@io
                        }
                        val streamName = "split_$idx.apk"
                        val declaredSize = if (entry.size > 0L) entry.size else -1L
                        BufferedInputStream(zip.getInputStream(entry), 64 * 1024).use { ins ->
                            opened.openWrite(streamName, 0, declaredSize).use { out ->
                                while (true) {
                                    if (task.cancelled.get()) break
                                    val n = ins.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    processedBytes += n
                                    val pct = ((processedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                    task.update(pct, entry.name.substringAfterLast('/'))
                                }
                                opened.fsync(out)
                            }
                        }
                    }

                    if (task.cancelled.get()) {
                        opened.abandon()
                        task.finish()
                        return@io
                    }

                    task.update(100, bundleFile.name, force = true)
                    val callbackIntent = Intent(appCtx, BundleInstallReceiver::class.java).apply {
                        action = BundleInstallReceiver.ACTION_BUNDLE_INSTALL_STATUS
                        setPackage(appCtx.packageName)
                    }
                    val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    } else {
                        PendingIntent.FLAG_UPDATE_CURRENT
                    }
                    val pendingIntent = PendingIntent.getBroadcast(
                        appCtx,
                        sessionId,
                        callbackIntent,
                        piFlags
                    )
                    opened.commit(pendingIntent.intentSender)
                    opened.close()
                    session = null
                }

                task.finish()
                if (externalCloseOnBack) {
                    activity.runOnUiThread { activity.closeExternalSession() }
                }
            } catch (t: Throwable) {
                runCatching { session?.abandon() }
                runCatching { session?.close() }
                task.finish()
                activity.runOnUiThread {
                    Notify.show(
                        activity,
                        t.message?.takeIf { it.isNotBlank() } ?: activity.getString(R.string.apk_invalid_package),
                        error = true
                    )
                    if (externalCloseOnBack) activity.closeExternalSession()
                }
            }
        }
    }

    /**
     * Filters multi-ABI universal bundles so only splits matching the device's best
     * supported CPU architecture (plus base, DPI, and language splits) are installed.
     */
    private fun selectCompatibleApkEntries(entries: List<ZipEntry>): List<ZipEntry> {
        if (entries.size <= 1) return entries
        val tagged = entries.map { it to detectAbiTag(it.name) }
        val presentAbis = tagged.mapNotNull { it.second }.toSet()
        if (presentAbis.isEmpty()) return entries

        val deviceAbisNormalized = Build.SUPPORTED_ABIS.map { it.lowercase(Locale.ROOT).replace('-', '_') }
        val chosenAbi = deviceAbisNormalized.firstOrNull { it in presentAbis } ?: return entries
        return tagged
            .filter { (_, abi) -> abi == null || abi == chosenAbi }
            .map { it.first }
    }

    private fun detectAbiTag(entryName: String): String? {
        val leaf = entryName.substringAfterLast('/').lowercase(Locale.ROOT)
            .removeSuffix(".apk")
            .replace('-', '_')
        // Check longest tokens first so "arm64_v8a" / "armeabi_v7a" / "x86_64" match before prefixes
        for (abi in KNOWN_ABIS) {
            if (leaf == abi ||
                leaf.endsWith(".$abi") ||
                leaf.endsWith("_$abi") ||
                leaf.contains(".config.$abi") ||
                leaf.contains("split_config.$abi")
            ) {
                return abi
            }
        }
        return null
    }

    companion object {
        val INSTALLABLE_EXTENSIONS = setOf("apk", "xapk", "apks", "apkm")
        private val BUNDLE_EXTENSIONS = setOf("xapk", "apks", "apkm")
        private val KNOWN_ABIS = listOf("arm64_v8a", "armeabi_v7a", "x86_64", "armeabi", "x86")
    }
}

