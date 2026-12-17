package com.supafile.app.engine

import java.io.File
import java.io.IOException

/** Replaces a file with a fully written sibling while retaining the old file on failure. */
internal object SafeFileReplace {
    internal fun commit(
        staged: File,
        target: File,
        rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) }
    ) {
        require(staged.parentFile?.canonicalFile == target.parentFile?.canonicalFile)
        if (!staged.isFile) throw IOException("Replacement file is missing: $staged")
        if (!target.exists()) {
            if (!rename(staged, target)) throw IOException("Could not commit replacement: $target")
            return
        }
        if (!target.isFile) throw IOException("Cannot replace a non-file: $target")
        val parent = target.parentFile ?: throw IOException("Missing destination directory")
        val backup = File.createTempFile(".supafile-backup-", ".tmp", parent)
        if (!backup.delete()) throw IOException("Could not prepare backup: $backup")
        if (!rename(target, backup)) throw IOException("Could not preserve original: $target")
        if (!runCatching { rename(staged, target) }.getOrDefault(false)) {
            if (!runCatching { rename(backup, target) }.getOrDefault(false)) {
                throw IOException("Replacement failed; original is preserved at $backup")
            }
            throw IOException("Could not commit replacement: $target")
        }
        // A failed cleanup leaves the original recoverable rather than losing data.
        backup.delete()
    }
}
