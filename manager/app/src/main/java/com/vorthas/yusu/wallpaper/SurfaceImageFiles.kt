/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.wallpaper

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Stage in the destination directory, then atomically replace the file without losing the old one. */
internal fun replaceSurfaceImage(
    directory: File,
    stem: String,
    extension: String,
    copy: (File) -> Boolean,
): File {
    val staged = File.createTempFile("${stem}_", ".tmp", directory)
    try {
        if (!copy(staged) || staged.length() == 0L) throw IOException("Empty surface image")
        val target = File(directory, "$stem$extension")
        if (!staged.renameTo(target)) {
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    } finally {
        staged.delete()
    }
}
