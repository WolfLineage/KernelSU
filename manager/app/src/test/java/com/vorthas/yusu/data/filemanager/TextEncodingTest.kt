package com.vorthas.yusu.data.filemanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class TextEncodingTest {
    private val chinese = "中文测试：文件编码\n第二行 utf-8 与 GBK"

    @Test
    fun detectsUtf8AndGbkWithoutBom() {
        val utf8 = chinese.toByteArray(StandardCharsets.UTF_8)
        val detectedUtf8 = TextEncoding.detect(utf8)
        assertEquals("UTF-8", detectedUtf8.label)
        assertEquals(chinese, TextEncoding.decodeAll(utf8, detectedUtf8))

        val gbk = TextEncoding.charsetFor("GBK")!!
        val gbkBytes = chinese.toByteArray(gbk)
        val detectedGbk = TextEncoding.detect(gbkBytes)
        assertEquals("GBK", detectedGbk.label)
        assertEquals(chinese, TextEncoding.decodeAll(gbkBytes, detectedGbk))
    }

    @Test
    fun detectsBomsAndHonorsManualOverride() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val utf8 = TextEncoding.detect(bom + chinese.toByteArray(StandardCharsets.UTF_8))
        assertEquals("UTF-8", utf8.label)
        assertEquals(3, utf8.bomLength)
        assertEquals(chinese, TextEncoding.decodeAll(bom + chinese.toByteArray(StandardCharsets.UTF_8), utf8))

        val utf16 = TextEncoding.detect(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            chinese.toByteArray(StandardCharsets.UTF_16LE))
        assertEquals("UTF-16LE", utf16.label)
        val forced = TextEncoding.detect(chinese.toByteArray(StandardCharsets.UTF_8), "GBK")
        assertEquals("GBK", forced.label)
    }

    @Test
    fun incrementalDecoderKeepsMultibyteCharAcrossChunks() {
        val gbk = TextEncoding.charsetFor("GBK")!!
        val bytes = chinese.toByteArray(gbk)
        // Split deliberately in the middle of a two-byte Chinese character.
        val cut = bytes.indexOfFirst { it < 0 } + 1
        assertTrue(cut > 0 && cut < bytes.size)
        val decoder = IncrementalTextDecoder(gbk)
        val first = decoder.decode(bytes.copyOfRange(0, cut), endOfInput = false)
        val second = decoder.decode(bytes.copyOfRange(cut, bytes.size), endOfInput = true)
        assertEquals(chinese, first + second)
    }
}
