package com.vorthas.yusu.ui.screen.filemanager

import com.vorthas.yusu.data.filemanager.FileEntry
import com.vorthas.yusu.data.filemanager.FileViewerRepository
import org.junit.Assert.assertEquals
import org.junit.Test

class FileManagerTapPolicyTest {

    private fun entry(path: String, isDir: Boolean = false): FileEntry = FileEntry(
        path = path,
        name = path.substringAfterLast('/'),
        isDirectory = isDir,
        size = if (isDir) 0L else 128L,
        lastModified = 0L,
        mode = if (isDir) "drwxr-xr-x" else "-rwxr-xr-x",
    )

    @Test
    fun pickModePicksExecutablesAndSpecialFilesInsteadOfExecutingOrOpening() {
        val sh = entry("/storage/emulated/0/run.sh")
        val bash = entry("/storage/emulated/0/setup.bash")
        val elf = entry("/data/local/tmp/mybin")
        val apk = entry("/storage/emulated/0/app.apk")
        val zip = entry("/storage/emulated/0/archive.zip")
        val txt = entry("/storage/emulated/0/notes.txt")
        val dir = entry("/storage/emulated/0/Download", isDir = true)

        assertEquals(EntryTapAction.PICK_FILE, resolveEntryTapAction(sh, pickMode = true) { false })
        assertEquals(EntryTapAction.PICK_FILE, resolveEntryTapAction(bash, pickMode = true) { false })
        assertEquals(EntryTapAction.PICK_FILE, resolveEntryTapAction(elf, pickMode = true) { true })
        assertEquals(EntryTapAction.PICK_FILE, resolveEntryTapAction(apk, pickMode = true) { false })
        assertEquals(EntryTapAction.PICK_FILE, resolveEntryTapAction(zip, pickMode = true) { false })
        assertEquals(EntryTapAction.PICK_FILE, resolveEntryTapAction(txt, pickMode = true) { false })
        assertEquals(EntryTapAction.NAVIGATE_DIR, resolveEntryTapAction(dir, pickMode = true) { false })
    }

    @Test
    fun normalModeExecutesScriptsAndElfsOutsideArchives() {
        val sh = entry("/storage/emulated/0/run.sh")
        val elf = entry("/data/local/tmp/mybin")
        val apk = entry("/storage/emulated/0/app.apk")
        val zip = entry("/storage/emulated/0/archive.zip")
        val txt = entry("/storage/emulated/0/notes.txt")
        val dir = entry("/storage/emulated/0/Download", isDir = true)
        val virtualSh = FileEntry(
            path = FileViewerRepository.archiveVirtualPath("/storage/emulated/0/a.zip", "scripts/run.sh"),
            name = "run.sh",
            isDirectory = false,
            size = 64L,
            lastModified = 0L,
            mode = "-rw-r--r--",
        )

        assertEquals(EntryTapAction.RUN_SCRIPT, resolveEntryTapAction(sh, pickMode = false) { false })
        assertEquals(EntryTapAction.RUN_SCRIPT, resolveEntryTapAction(elf, pickMode = false) { true })
        assertEquals(EntryTapAction.OPEN_FILE, resolveEntryTapAction(virtualSh, pickMode = false) { false })
        assertEquals(EntryTapAction.OPEN_FILE, resolveEntryTapAction(apk, pickMode = false) { false })
        assertEquals(EntryTapAction.OPEN_FILE, resolveEntryTapAction(zip, pickMode = false) { false })
        assertEquals(EntryTapAction.OPEN_FILE, resolveEntryTapAction(txt, pickMode = false) { false })
        assertEquals(EntryTapAction.NAVIGATE_DIR, resolveEntryTapAction(dir, pickMode = false) { false })
    }

    @Test
    fun searchDialogPicksAllFilesInPickMode() {
        assertEquals(
            SearchFileTapAction.PICK_FILE,
            resolveSearchFileTapAction("/storage/emulated/0/run.sh", pickMode = true) { false },
        )
        assertEquals(
            SearchFileTapAction.PICK_FILE,
            resolveSearchFileTapAction("/data/local/tmp/tool", pickMode = true) { true },
        )
        assertEquals(
            SearchFileTapAction.PICK_FILE,
            resolveSearchFileTapAction("/storage/emulated/0/app.apk", pickMode = true) { false },
        )
        assertEquals(
            SearchFileTapAction.PICK_FILE,
            resolveSearchFileTapAction("/storage/emulated/0/readme.txt", pickMode = true) { false },
        )

        // Normal mode preserves parent-navigation for executables/APKs and open for regular files.
        assertEquals(
            SearchFileTapAction.NAVIGATE_PARENT,
            resolveSearchFileTapAction("/storage/emulated/0/run.sh", pickMode = false) { false },
        )
        assertEquals(
            SearchFileTapAction.NAVIGATE_PARENT,
            resolveSearchFileTapAction("/data/local/tmp/tool", pickMode = false) { true },
        )
        assertEquals(
            SearchFileTapAction.NAVIGATE_PARENT,
            resolveSearchFileTapAction("/storage/emulated/0/app.apk", pickMode = false) { false },
        )
        assertEquals(
            SearchFileTapAction.OPEN_FILE,
            resolveSearchFileTapAction("/storage/emulated/0/readme.txt", pickMode = false) { false },
        )
    }
}
