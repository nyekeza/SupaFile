package com.supafile.app.ui

import com.supafile.app.model.FileItem

/**
 * Every fragment that shows a selectable file list speaks this contract, so
 * [com.supafile.app.MainActivity] does not branch on concrete fragment types
 * every time it touches a selection or refreshes the screen.
 */
interface ListHost {
    fun refresh()
    fun clearSelection()
    fun selectedItems(): List<FileItem>
    fun selectSimilar(): Int
    fun selectAll()
    fun scrollToTop()

    companion object {
        /**
         * Exact file-type similarity:
         * - Folders match folders.
         * - Files with an extension match exact extension (`*.apk` -> `*.apk`, `*.jpg` -> `*.jpg`, never `*.png`).
         * - Extensionless files match other extensionless files.
         */
        fun isExactSimilar(candidate: FileItem, seed: FileItem): Boolean {
            if (candidate.isDirectory || seed.isDirectory) {
                return candidate.isDirectory && seed.isDirectory
            }
            return if (seed.extension.isNotEmpty()) {
                candidate.extension.equals(seed.extension, ignoreCase = true)
            } else {
                candidate.extension.isEmpty()
            }
        }
    }
}

