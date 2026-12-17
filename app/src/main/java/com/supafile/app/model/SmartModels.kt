package com.supafile.app.model

/** Group of byte-identical duplicate files. */
data class DuplicateGroup(
    val hash: String,
    val files: List<FileItem>,
    val fileSize: Long
) {
    fun reclaimableBytes(): Long {
        if (files.size <= 1) return 0L
        return files.drop(1).sumOf { it.size.takeIf { s -> s > 0L } ?: fileSize }
    }
}

