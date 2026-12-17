package com.supafile.app.engine

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import com.supafile.app.R
import com.supafile.app.model.Category
import com.supafile.app.model.FileItem
import com.supafile.app.model.FileUtils
import com.supafile.app.util.AppPrefs
import com.supafile.app.util.PermissionHelper
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale

/**
 * Android SAF [DocumentsProvider] exposing internal and removable storage to external apps,
 * with canonical root-boundary checks, hidden Trash/locked folders, and SQLite search.
 */
class SupaFileDocumentsProvider : DocumentsProvider() {

    override fun onCreate(): Boolean = true

    private fun requireCtx(): Context =
        context ?: throw IllegalStateException("Context unavailable")

    private data class MountedRoot(
        val rootId: String,
        val title: String,
        val summary: String,
        val dir: File,
        val isPrimary: Boolean
    )

    private fun activeRoots(ctx: Context): List<MountedRoot> {
        if (!PermissionHelper.hasStorageAccess(ctx)) return emptyList()
        val out = ArrayList<MountedRoot>(4)
        val internal = FileUtils.internalRoot()
        if (internal.isDirectory) {
            out.add(
                MountedRoot(
                    rootId = ROOT_PRIMARY,
                    title = ctx.getString(R.string.app_name),
                    summary = "Internal storage",
                    dir = internal,
                    isPrimary = true
                )
            )
        }
        for (vol in FileUtils.refreshStorageVolumes(ctx)) {
            if (!vol.isRemovable) continue
            val d = File(vol.path)
            if (!d.isDirectory || !d.canRead()) continue
            val slug = d.name.replace(Regex("[^A-Za-z0-9_\\-]"), "_").ifEmpty { "ext" }
            out.add(
                MountedRoot(
                    rootId = "vol_$slug",
                    title = "${ctx.getString(R.string.app_name)} · ${vol.label}",
                    summary = vol.label,
                    dir = d,
                    isPrimary = false
                )
            )
        }
        return out
    }

    private fun docIdFor(root: MountedRoot, file: File): String {
        val rootCanon = runCatching { root.dir.canonicalPath }.getOrElse { root.dir.absolutePath }.trimEnd('/')
        val fileCanon = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }.trimEnd('/')
        val rel = if (fileCanon == rootCanon) {
            ""
        } else if (fileCanon.startsWith("$rootCanon/")) {
            fileCanon.substring(rootCanon.length + 1)
        } else {
            return "${root.rootId}:"
        }
        return "${root.rootId}:$rel"
    }

    private fun resolveDocId(ctx: Context, documentId: String): Pair<MountedRoot, File> {
        val colon = documentId.indexOf(':')
        if (colon <= 0) throw FileNotFoundException("Invalid document ID")
        val rootId = documentId.substring(0, colon)
        val rel = documentId.substring(colon + 1)
        val root = activeRoots(ctx).firstOrNull { it.rootId == rootId }
            ?: throw FileNotFoundException("Storage root unavailable")
        val target = resolveSafePath(root.dir, rel)
            ?: throw FileNotFoundException("Outside storage root")
        val prefs = AppPrefs(ctx)
        if (isRestrictedTarget(prefs, root.dir, target)) {
            throw FileNotFoundException("Restricted path")
        }
        return root to target
    }

    private fun isRestrictedTarget(prefs: AppPrefs, rootDir: File, target: File): Boolean {
        val root = runCatching { rootDir.canonicalFile }.getOrNull() ?: return true
        val canonical = runCatching { target.canonicalFile }.getOrNull() ?: return true
        if (!isCanonicalDescendant(root, canonical)) return true
        if (canonical == root) return false
        val paths = listOf(target.absoluteFile, canonical)
        for (file in paths) {
            val path = file.absolutePath
            if (prefs.isPathInsideLockedFolder(path) || Excluder.isAndroidPrivatePath(path)) return true
            var cur: File? = file
            while (cur != null && cur != root && cur != rootDir) {
                if (FileOps.isTrashDirName(cur.name) || FileOps.isPendingOrTrashedName(cur.name)) return true
                cur = cur.parentFile
            }
        }
        // Locked paths are stored in their original spelling; compare canonical paths too.
        return prefs.lockedFolders().any { locked ->
            isCanonicalDescendant(File(locked), canonical)
        }
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val ctx = requireCtx()
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        for (r in activeRoots(ctx)) {
            val stats = FileUtils.storageStats(r.dir)
            val flags = Root.FLAG_LOCAL_ONLY or
                Root.FLAG_SUPPORTS_IS_CHILD or
                Root.FLAG_SUPPORTS_SEARCH
            result.newRow().apply {
                add(Root.COLUMN_ROOT_ID, r.rootId)
                add(Root.COLUMN_DOCUMENT_ID, "${r.rootId}:")
                add(Root.COLUMN_TITLE, r.title)
                add(Root.COLUMN_SUMMARY, r.summary)
                add(Root.COLUMN_FLAGS, flags)
                add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                add(Root.COLUMN_AVAILABLE_BYTES, stats.freeBytes)
                add(Root.COLUMN_CAPACITY_BYTES, stats.totalBytes)
            }
        }
        return result
    }

    override fun isChildDocument(parentDocumentId: String?, documentId: String?): Boolean {
        if (parentDocumentId.isNullOrEmpty() || documentId.isNullOrEmpty()) return false
        val ctx = context ?: return false
        return try {
            val (pRoot, parentFile) = resolveDocId(ctx, parentDocumentId)
            val (cRoot, childFile) = resolveDocId(ctx, documentId)
            pRoot.rootId == cRoot.rootId && isCanonicalDescendant(parentFile, childFile)
        } catch (_: Exception) {
            false
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val ctx = requireCtx()
        val (root, file) = resolveDocId(ctx, documentId)
        if (!file.exists()) throw FileNotFoundException("Not found: $documentId")
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        includeFile(cursor, root, file)
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val ctx = requireCtx()
        val prefs = AppPrefs(ctx)
        val showHidden = prefs.showHidden
        val (root, parentDir) = resolveDocId(ctx, parentDocumentId)
        if (!parentDir.isDirectory) throw FileNotFoundException("Not a directory")

        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val children = parentDir.listFiles().orEmpty()
            .filter { child ->
                (showHidden || !child.name.startsWith(".")) &&
                    !isRestrictedTarget(prefs, root.dir, child)
            }
            .sortedWith(
                compareBy<File> { !it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )

        for (child in children) {
            includeFile(cursor, root, child)
        }
        cursor.setNotificationUri(
            ctx.contentResolver,
            DocumentsContract.buildChildDocumentsUri("${ctx.packageName}.documents", parentDocumentId)
        )
        return cursor
    }

    override fun querySearchDocuments(
        rootId: String,
        query: String,
        projection: Array<out String>?
    ): Cursor {
        val ctx = requireCtx()
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return cursor
        val root = activeRoots(ctx).firstOrNull { it.rootId == rootId } ?: return cursor
        val prefs = AppPrefs(ctx)
        val showHidden = prefs.showHidden

        if (root.isPrimary) {
            val hits = Repo.index(ctx).search(trimmed, 80, showHidden)
            for (hit in hits) {
                val f = File(hit.path)
                if (f.exists() && !isRestrictedTarget(prefs, root.dir, f)) {
                    includeFile(cursor, root, f)
                }
            }
        } else {
            val needle = trimmed.lowercase(Locale.ROOT)
            val queue = ArrayDeque<File>()
            queue.add(root.dir)
            var matched = 0
            var visitedDirs = 0
            while (queue.isNotEmpty() && matched < 80 && visitedDirs < 400) {
                val dir = queue.removeFirst()
                visitedDirs++
                val kids = dir.listFiles() ?: continue
                for (k in kids) {
                    if (!showHidden && k.name.startsWith(".")) continue
                    if (isRestrictedTarget(prefs, root.dir, k)) continue
                    if (k.name.lowercase(Locale.ROOT).contains(needle)) {
                        includeFile(cursor, root, k)
                        matched++
                        if (matched >= 80) break
                    }
                    if (k.isDirectory && runCatching { k.canonicalFile == k.absoluteFile }.getOrDefault(false)) queue.add(k)
                }
            }
        }
        return cursor
    }

    override fun getDocumentType(documentId: String): String {
        val ctx = requireCtx()
        val (_, file) = resolveDocId(ctx, documentId)
        return mimeForFile(file)
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val ctx = requireCtx()
        val (_, file) = resolveDocId(ctx, documentId)
        if (!file.exists()) throw FileNotFoundException("File does not exist")
        if (mode != "r" || !file.isFile) throw FileNotFoundException("Read-only file source")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point?,
        signal: CancellationSignal?
    ): AssetFileDescriptor {
        val ctx = requireCtx()
        val (_, file) = resolveDocId(ctx, documentId)
        if (!file.isFile) throw FileNotFoundException("Not a file")
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0L, file.length())
    }

    private fun mimeForFile(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        return FileUtils.mimeTypeOf(FileItem.extensionOf(file.name))
    }

    private fun includeFile(cursor: MatrixCursor, root: MountedRoot, file: File) {
        val isRoot = file == root.dir
        val isDir = file.isDirectory
        var flags = 0
        if (!isDir && FileUtils.categoryOfExtension(FileItem.extensionOf(file.name)) == Category.IMAGES) {
            flags = flags or Document.FLAG_SUPPORTS_THUMBNAIL
        }

        val displayName = if (isRoot) root.summary else file.name
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, docIdFor(root, file))
            add(Document.COLUMN_MIME_TYPE, mimeForFile(file))
            add(Document.COLUMN_DISPLAY_NAME, displayName)
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, flags)
            add(Document.COLUMN_SIZE, if (isDir) 0L else file.length())
        }
    }

    companion object {
        const val ROOT_PRIMARY = "primary"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_AVAILABLE_BYTES,
            Root.COLUMN_CAPACITY_BYTES
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
        )

        /**
         * Resolves [relativePath] strictly within [rootDir]'s canonical subtree.
         * Returns `null` on NUL bytes, `..` traversal, or symlink escape outside [rootDir].
         */
        fun resolveSafePath(rootDir: File, relativePath: String): File? {
            if (relativePath.indexOf('\u0000') >= 0) return null
            val rootCanon = runCatching { rootDir.canonicalPath }.getOrNull() ?: return null
            val cleanRel = relativePath.replace('\\', '/').trim('/')
            if (cleanRel.isEmpty()) return File(rootCanon)
            for (seg in cleanRel.split('/')) {
                if (seg == "..") return null
            }
            val candidate = File(rootCanon, cleanRel)
            val candCanon = runCatching { candidate.canonicalPath }.getOrNull() ?: return null
            val prefix = if (rootCanon.endsWith(File.separator)) rootCanon else rootCanon + File.separator
            return if (candCanon == rootCanon || candCanon.startsWith(prefix)) candidate else null
        }

        /** True when [child] is canonically equal to or strictly inside [parent]. */
        fun isCanonicalDescendant(parent: File, child: File): Boolean {
            val pCanon = runCatching { parent.canonicalPath }.getOrNull() ?: return false
            val cCanon = runCatching { child.canonicalPath }.getOrNull() ?: return false
            val prefix = if (pCanon.endsWith(File.separator)) pCanon else pCanon + File.separator
            return cCanon == pCanon || cCanon.startsWith(prefix)
        }
    }
}

