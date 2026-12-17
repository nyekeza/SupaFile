package com.supafile.app.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.supafile.app.MainActivity
import com.supafile.app.R
import com.supafile.app.engine.FileOps
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppExecutors
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.ExternalOpen
import com.supafile.app.util.ThemeHelper
import java.io.File

/**
 * Lightweight trampoline for external `ACTION_VIEW` and `ACTION_SEND` intents: opens built-in
 * viewers directly in the caller's task so pressing Back returns straight to the sending app.
 */
class ExternalOpenActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = AppPrefs(this)
        ThemeHelper.applyTheme(this, prefs)
        super.onCreate(savedInstanceState)

        val src = intent
        if (src == null) {
            closeSelf()
            return
        }

        val action = src.action
        val uris = ExternalOpen.extractUris(src)
        val intentMime = src.type
        val sharedText = src.getStringExtra(Intent.EXTRA_TEXT)
        val sharedSubject = src.getStringExtra(Intent.EXTRA_SUBJECT)

        if (uris.isEmpty() && sharedText.isNullOrBlank()) {
            closeSelf()
            return
        }

        // Fast-path: single readable local file already on disk
        if (uris.size == 1) {
            val direct = ExternalOpen.tryResolveReadableLocalFile(this, uris[0], prefs)
            if (direct != null) {
                val fallbackWriteUri = if (action == Intent.ACTION_VIEW &&
                    !direct.canWrite() &&
                    direct.parentFile?.canWrite() != true
                ) {
                    ExternalOpen.resolveWritableContentUri(this, src, uris[0])
                } else null
                routeResolvedFiles(
                    files = listOf(direct),
                    isSendAction = action != Intent.ACTION_VIEW,
                    writeBackUri = fallbackWriteUri
                )
                return
            }
        }

        val appCtx = applicationContext
        val singleWriteBackUri = if (uris.size == 1 && action == Intent.ACTION_VIEW) {
            ExternalOpen.resolveWritableContentUri(this, src, uris[0])
        } else null
        AppExecutors.viewer {
            var batchDir: File? = null
            val resolved = ArrayList<File>()
            if (uris.isNotEmpty()) {
                for (u in uris) {
                    val local = ExternalOpen.tryResolveReadableLocalFile(appCtx, u, prefs)
                    if (local != null) {
                        resolved.add(local)
                        continue
                    }
                    val dir = batchDir ?: ExternalOpen.createBatchCacheDir(appCtx).also { batchDir = it }
                    val staged = ExternalOpen.stageUriToDir(
                        context = appCtx,
                        uri = u,
                        intentMime = if (uris.size == 1) intentMime else null,
                        targetDir = dir,
                        uniqueIfExists = false
                    )
                    if (staged != null && staged.isFile) {
                        resolved.add(staged)
                    }
                }
            } else if (!sharedText.isNullOrBlank()) {
                val dir = batchDir ?: ExternalOpen.createBatchCacheDir(appCtx).also { batchDir = it }
                val note = ExternalOpen.stageSharedText(
                    text = sharedText,
                    subject = sharedSubject,
                    targetDir = dir,
                    uniqueIfExists = false
                )
                if (note != null && note.isFile) {
                    resolved.add(note)
                }
            }

            var savedUnsupportedName: String? = null
            if (action != Intent.ACTION_VIEW && resolved.isNotEmpty()) {
                val singleProbe = FileItem.fromFile(resolved.first())
                if (resolved.size == 1 && !QuickView.canOpenBuiltIn(singleProbe)) {
                    savedUnsupportedName = ExternalOpen.saveCopyToDownloadsBlocking(
                        appCtx,
                        resolved.first()
                    )
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (resolved.isEmpty()) {
                    Toast.makeText(
                        appCtx,
                        getString(R.string.msg_could_not_import_that_file),
                        Toast.LENGTH_SHORT
                    ).show()
                    closeSelf()
                    return@runOnUiThread
                }
                if (savedUnsupportedName != null) {
                    Toast.makeText(
                        appCtx,
                        getString(R.string.msg_saved_to_downloads, savedUnsupportedName),
                        Toast.LENGTH_SHORT
                    ).show()
                    closeSelf()
                    return@runOnUiThread
                }
                routeResolvedFiles(
                    files = resolved,
                    isSendAction = action != Intent.ACTION_VIEW,
                    writeBackUri = singleWriteBackUri
                )
            }
        }
    }

    private fun routeResolvedFiles(
        files: List<File>,
        isSendAction: Boolean,
        writeBackUri: android.net.Uri? = null
    ) {
        val items = files.map { FileItem.fromFile(it) }
        if (items.size > 1 && items.all { FileUtils.categoryOf(it) == Category.IMAGES }) {
            ImageViewer.open(this, items.first(), externalSession = true, siblings = items)
            closeSelf()
            return
        }

        val target = items.firstOrNull { QuickView.canOpenBuiltIn(it) } ?: items.first()
        if (QuickView.opensStandaloneActivity(target)) {
            QuickView.openBuiltIn(this, target, externalSession = true, writeBackUri = writeBackUri)
            closeSelf()
            return
        }

        if (QuickView.canOpenBuiltIn(target)) {
            // Dialog/browser-hosted formats (.apk, .zip/.tar/.gz): open MainActivity in
            // external-close-on-back mode so dismissing or backing out closes SupaFile.
            val hostIntent = Intent(this, MainActivity::class.java).apply {
                putExtra(ExternalOpen.EXTRA_EXTERNAL_FILE_PATH, target.path)
                putExtra(ExternalOpen.EXTRA_EXTERNAL_CLOSE_ON_BACK, true)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(hostIntent)
            closeSelf()
            return
        }

        if (!isSendAction && FileOps.open(this, target)) {
            closeSelf()
            return
        }

        Toast.makeText(
            applicationContext,
            getString(R.string.msg_no_app_can_open_this_file),
            Toast.LENGTH_SHORT
        ).show()
        closeSelf()
    }

    private fun closeSelf() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}

