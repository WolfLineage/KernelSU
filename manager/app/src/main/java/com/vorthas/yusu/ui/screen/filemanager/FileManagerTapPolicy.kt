package com.vorthas.yusu.ui.screen.filemanager

import com.vorthas.yusu.data.filemanager.FileEntry
import com.vorthas.yusu.data.filemanager.FileViewerRepository

internal enum class EntryTapAction {
    NAVIGATE_DIR,
    PICK_FILE,
    RUN_SCRIPT,
    OPEN_FILE,
}

internal enum class SearchFileTapAction {
    PICK_FILE,
    NAVIGATE_PARENT,
    OPEN_FILE,
}

private val SHELL_SCRIPT_EXTENSIONS = listOf(".sh", ".bash", ".zsh", ".ksh", ".fish")

internal fun isShellScriptName(name: String): Boolean {
    val lower = name.lowercase()
    return SHELL_SCRIPT_EXTENSIONS.any { lower.endsWith(it) }
}

/**
 * Pure tap-resolution policy for a file-manager row.
 * In [pickMode], directories still navigate while every regular file (including `.sh`,
 * ELF binaries, `.apk`, archives, etc.) must be picked rather than executed or opened.
 */
internal fun resolveEntryTapAction(
    entry: FileEntry,
    pickMode: Boolean,
    isElf: (String) -> Boolean,
): EntryTapAction {
    if (entry.isDirectory) return EntryTapAction.NAVIGATE_DIR
    if (pickMode) return EntryTapAction.PICK_FILE
    val isArchiveVirtual = FileViewerRepository.parseArchiveVirtual(entry.path) != null
    if (!isArchiveVirtual && (isShellScriptName(entry.name) || isElf(entry.path))) {
        return EntryTapAction.RUN_SCRIPT
    }
    return EntryTapAction.OPEN_FILE
}

/**
 * Pure tap-resolution policy for a file hit in [SearchDialog].
 * In [pickMode], tapping any file immediately picks it instead of jumping to its parent.
 */
internal fun resolveSearchFileTapAction(
    path: String,
    pickMode: Boolean,
    isElf: (String) -> Boolean,
): SearchFileTapAction {
    if (pickMode) return SearchFileTapAction.PICK_FILE
    val lower = path.lowercase()
    return if (
        lower.endsWith(".apk") || lower.endsWith(".apks") ||
        isShellScriptName(path) || isElf(path)
    ) {
        SearchFileTapAction.NAVIGATE_PARENT
    } else {
        SearchFileTapAction.OPEN_FILE
    }
}
