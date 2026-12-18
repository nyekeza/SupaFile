package com.supafile.app.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Restores directory contents without replacing existing files or following symlinks. */
internal object TrashFolderMerge {
    data class Result(val renamedConflicts: Boolean)

    fun merge(source: File, destination: File, uniqueFile: (File) -> File): Result {
        var renamed = false
        fun move(src: File, dst: File) {
            val sourceLink = Files.isSymbolicLink(src.toPath())
            val targetLink = Files.isSymbolicLink(dst.toPath())
            if (!sourceLink && src.isDirectory && !targetLink && dst.isDirectory) {
                val children = src.listFiles() ?: throw IOException("Cannot read ${src.name}")
                for (child in children) move(child, File(dst, child.name))
                if (!src.delete()) throw IOException("Cannot remove restored folder ${src.name}")
            } else {
                val target = if (dst.exists() || targetLink) {
                    renamed = true
                    var candidate = uniqueFile(dst)
                    var suffix = 1
                    while (candidate.exists() || Files.isSymbolicLink(candidate.toPath()) || candidate == dst) {
                        candidate = File(dst.parentFile, "${dst.name} ($suffix)")
                        suffix++
                    }
                    candidate
                } else dst
                if (!src.renameTo(target)) throw IOException("Cannot restore ${src.name}")
            }
        }
        if (Files.isSymbolicLink(source.toPath()) || !source.isDirectory ||
            Files.isSymbolicLink(destination.toPath()) || !destination.isDirectory ||
            source.canonicalFile == destination.canonicalFile
        ) throw IOException("Invalid restore folders")
        move(source, destination)
        return Result(renamed)
    }
}
