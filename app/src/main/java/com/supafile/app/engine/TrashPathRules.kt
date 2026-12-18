package com.supafile.app.engine

import java.io.File

/** Computes a nested restore destination without allowing paths to escape either root. */
internal object TrashPathRules {
    fun originalPath(trashRoot: File, originalRoot: File, item: File): File? {
        val root = runCatching { trashRoot.canonicalFile }.getOrNull() ?: return null
        val child = runCatching { item.canonicalFile }.getOrNull() ?: return null
        val original = runCatching { originalRoot.canonicalFile }.getOrNull() ?: return null
        val prefix = root.path.trimEnd(File.separatorChar) + File.separator
        if (child == root) return original
        if (!child.path.startsWith(prefix)) return null
        val relative = child.path.removePrefix(prefix)
        val result = runCatching { File(original, relative).canonicalFile }.getOrNull() ?: return null
        val destPrefix = original.path.trimEnd(File.separatorChar) + File.separator
        return result.takeIf { it.path.startsWith(destPrefix) }
    }
}
