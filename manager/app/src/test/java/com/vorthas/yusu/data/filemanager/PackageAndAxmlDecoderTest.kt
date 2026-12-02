package com.vorthas.yusu.data.filemanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PackageAndAxmlDecoderTest {

    private val samplePackages = setOf(
        "android",
        "com.vorthas",
        "com.tencent.mm",
        "com.android.settings",
        "org.telegram.messenger",
    )

    @Test
    fun matchesAndroidDataObbMediaAndRootDataContainers() {
        assertEquals(
            "com.tencent.mm",
            matchDirectoryPackageName("/storage/emulated/0/Android/data", "com.tencent.mm", samplePackages),
        )
        assertEquals(
            "org.telegram.messenger",
            matchDirectoryPackageName("/sdcard/Android/media/", "org.telegram.messenger", samplePackages),
        )
        assertEquals(
            "com.vorthas",
            matchDirectoryPackageName("/storage/emulated/0/Android/obb", "com.vorthas", samplePackages),
        )
        assertEquals(
            "android",
            matchDirectoryPackageName("/data/data", "android", samplePackages),
        )
        assertEquals(
            "com.android.settings",
            matchDirectoryPackageName("/data/user/0", "com.android.settings", samplePackages),
        )
        assertEquals(
            "com.tencent.mm",
            matchDirectoryPackageName("/data/user_de/10", "com.tencent.mm", samplePackages),
        )
    }

    @Test
    fun matchesDataAppHashedDirectoriesAndArbitraryPackageFoldersWithoutFalsePositives() {
        // Android 11+ double-hashed /data/app layout
        assertEquals(
            "com.vorthas",
            matchDirectoryPackageName(
                "/data/app/~~5-tkX4MEjFQzp7ktjZsQaQ==",
                "com.vorthas-usfSZjJ90usTUpQvekxvcQ==",
                samplePackages,
            ),
        )
        // Legacy /data/app/<pkg>-1 layout
        assertEquals(
            "com.tencent.mm",
            matchDirectoryPackageName("/data/app", "com.tencent.mm-1", samplePackages),
        )
        // Arbitrary backup folder named after an installed package
        assertEquals(
            "com.tencent.mm",
            matchDirectoryPackageName("/storage/emulated/0/Backups", "com.tencent.mm", samplePackages),
        )
        // Plain "android" / "Android" outside explicit app containers must NOT match framework "android"
        assertNull(matchDirectoryPackageName("/storage/emulated/0", "Android", samplePackages))
        assertNull(matchDirectoryPackageName("/storage/emulated/0", "android", samplePackages))
        assertNull(matchDirectoryPackageName("/storage/emulated/0/Android/data", "com.uninstalled.app", samplePackages))
    }

    @Test
    fun extractsUserIdHintsFromMultiUserPaths() {
        assertEquals(0, extractPathUserIdHint("/data/user/0"))
        assertEquals(10, extractPathUserIdHint("/data/user_de/10"))
        assertEquals(999, extractPathUserIdHint("/storage/emulated/999/Android/data"))
        assertNull(extractPathUserIdHint("/storage/emulated/0"))
    }

    @Test
    fun decodesCompiledBinaryManifestXml() {
        val axml = buildMinimalManifestAxml()
        assertTrue(AxmlDecoder.isBinaryXml(axml))
        assertFalse(AxmlDecoder.isBinaryXml("<?xml version=\"1.0\"?>".toByteArray()))

        val xml = AxmlDecoder.decode(axml)
        assertNotNull(xml)
        assertTrue(xml!!.contains("<manifest"))
        assertTrue(xml.contains("xmlns:android=\"http://schemas.android.com/apk/res/android\""))
        assertTrue(xml.contains("package=\"com.vorthas\""))
        assertTrue(xml.contains("android:versionCode=\"35353\""))
        assertTrue(xml.contains("<uses-permission android:name=\"android.permission.INTERNET\" />"))
        assertTrue(xml.contains("</manifest>"))
    }

    /** Build a valid little-endian AXML document with StringPool + ResourceMap + Namespace + Elements. */
    private fun buildMinimalManifestAxml(): ByteArray {
        // String pool indices:
        // 0: "" (mapped via resourceIds[0] = 0x0101021b -> versionCode)
        // 1: "" (mapped via resourceIds[1] = 0x01010003 -> name)
        // 2: "android"
        // 3: "http://schemas.android.com/apk/res/android"
        // 4: "manifest"
        // 5: "package"
        // 6: "com.vorthas"
        // 7: "uses-permission"
        // 8: "android.permission.INTERNET"
        val poolStrings = listOf(
            "",
            "",
            "android",
            "http://schemas.android.com/apk/res/android",
            "manifest",
            "package",
            "com.vorthas",
            "uses-permission",
            "android.permission.INTERNET",
        )

        val strData = ByteArrayOutputStream()
        val offsets = IntArray(poolStrings.size)
        for ((i, s) in poolStrings.withIndex()) {
            offsets[i] = strData.size()
            val leLen = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(s.length.toShort()).array()
            strData.write(leLen)
            strData.write(s.toByteArray(Charsets.UTF_16LE))
            strData.write(byteArrayOf(0, 0))
        }
        while (strData.size() % 4 != 0) strData.write(0)
        val strBytes = strData.toByteArray()
        val spHeaderSize = 28
        val stringsStart = spHeaderSize + poolStrings.size * 4
        val spChunkSize = stringsStart + strBytes.size
        val spBuf = ByteBuffer.allocate(spChunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0001)
            putShort(spHeaderSize.toShort())
            putInt(spChunkSize)
            putInt(poolStrings.size)
            putInt(0) // styleCount
            putInt(0) // UTF-16
            putInt(stringsStart)
            putInt(0) // stylesStart
            offsets.forEach { putInt(it) }
            put(strBytes)
        }.array()

        // Resource map for indices 0 and 1
        val resMapBuf = ByteBuffer.allocate(8 + 2 * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0180)
            putShort(8)
            putInt(16)
            putInt(0x0101021b) // versionCode
            putInt(0x01010003) // name
        }.array()

        val startNs = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0100); putShort(16); putInt(24)
            putInt(1); putInt(-1)
            putInt(2); putInt(3)
        }.array()

        // <manifest package="com.vorthas" android:versionCode="35353">
        val startManifest = ByteBuffer.allocate(36 + 2 * 20).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0102); putShort(16); putInt(36 + 40)
            putInt(2); putInt(-1)
            putInt(-1); putInt(4) // name="manifest"
            putShort(20); putShort(20); putShort(2) // attrStart, attrSize, attrCount
            putShort(0); putShort(0); putShort(0)
            // attr 0: package="com.vorthas"
            putInt(-1); putInt(5); putInt(6)
            putShort(8); put(0); put(0x03); putInt(6)
            // attr 1: android:versionCode="35353"
            putInt(3); putInt(0); putInt(-1)
            putShort(8); put(0); put(0x10); putInt(35353)
        }.array()

        // <uses-permission android:name="android.permission.INTERNET" />
        val startPerm = ByteBuffer.allocate(36 + 20).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0102); putShort(16); putInt(56)
            putInt(3); putInt(-1)
            putInt(-1); putInt(7) // uses-permission
            putShort(20); putShort(20); putShort(1)
            putShort(0); putShort(0); putShort(0)
            putInt(3); putInt(1); putInt(8)
            putShort(8); put(0); put(0x03); putInt(8)
        }.array()

        val endPerm = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0103); putShort(16); putInt(24)
            putInt(3); putInt(-1)
            putInt(-1); putInt(7)
        }.array()

        val endManifest = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0103); putShort(16); putInt(24)
            putInt(4); putInt(-1)
            putInt(-1); putInt(4)
        }.array()

        val endNs = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0101); putShort(16); putInt(24)
            putInt(5); putInt(-1)
            putInt(2); putInt(3)
        }.array()

        val bodySize = spBuf.size + resMapBuf.size + startNs.size +
            startManifest.size + startPerm.size + endPerm.size + endManifest.size + endNs.size
        val total = 8 + bodySize
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0003)
            putShort(8)
            putInt(total)
            put(spBuf)
            put(resMapBuf)
            put(startNs)
            put(startManifest)
            put(startPerm)
            put(endPerm)
            put(endManifest)
            put(endNs)
        }.array()
    }
}
