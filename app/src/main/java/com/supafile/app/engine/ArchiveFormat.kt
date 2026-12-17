package com.supafile.app.engine

/** Formats we can create; reading an archive does not imply that we can write it. */
enum class ArchiveFormat(val label: String, val suffix: String) {
    ZIP("ZIP", ".zip"),
    SEVEN_Z("7z", ".7z"),
    TAR("TAR", ".tar"),
    TAR_GZ("TAR.GZ", ".tar.gz");

    fun fileName(name: String): String {
        val value = name.trim().ifEmpty { "Archive" }
        if (value.endsWith(suffix, ignoreCase = true)) return value
        val other = entries.sortedByDescending { it.suffix.length }
            .firstOrNull { value.endsWith(it.suffix, ignoreCase = true) }
        val stem = if (other != null) value.dropLast(other.suffix.length) else value
        return stem.ifBlank { "Archive" } + suffix
    }
}
