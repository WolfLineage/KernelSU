package com.vorthas.yusu.data.filemanager

import org.junit.Assert.assertEquals
import org.junit.Test

class FileTypeClassifierTest {
    @Test
    fun commonExtensionsGetDistinctCategories() {
        val cases = mapOf(
            "test.txt" to FileTypeClassifier.Category.TEXT,
            "run.log" to FileTypeClassifier.Category.TEXT,
            "notes.md" to FileTypeClassifier.Category.TEXT,
            "module.prop" to FileTypeClassifier.Category.SCRIPT,
            "build.gradle" to FileTypeClassifier.Category.OTHER,
            "app.apk" to FileTypeClassifier.Category.APK,
            "framework.apk.1" to FileTypeClassifier.Category.APK,
            "data.zip" to FileTypeClassifier.Category.ARCHIVE,
            "classes.dex" to FileTypeClassifier.Category.CODE,
            "theme.ttf" to FileTypeClassifier.Category.FONT,
            "db.sqlite" to FileTypeClassifier.Category.DATA,
            "report.pdf" to FileTypeClassifier.Category.PDF,
            "sheet.csv" to FileTypeClassifier.Category.SHEET,
            "unknown.xyz" to FileTypeClassifier.Category.OTHER,
        )
        cases.forEach { (name, expected) ->
            assertEquals(name, expected, FileTypeClassifier.of(name))
        }
        assertEquals(FileTypeClassifier.Category.FOLDER, FileTypeClassifier.of("anything.txt", true))
    }
}
