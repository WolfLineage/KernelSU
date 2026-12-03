package com.vorthas.yusu.data.filemanager

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Text encoding detection and incremental decoding for the file viewer.
 *
 * MT Manager reads Chinese Windows files correctly because it detects the charset before
 * decoding. The previous viewer always used UTF-8, so every GBK/GB18030 file was rendered
 * as U+FFFD. Detection order here is: BOM, strict UTF-8, strict GB18030, then a UTF-16
 * heuristic. Unsupported charsets fall back to UTF-8 instead of failing the whole file.
 */
object TextEncoding {

    data class Detected(val charset: Charset, val label: String, val bomLength: Int)

    /** Labels exposed in the editor's encoding chooser. "自动" means auto-detect. */
    val choices: List<String> = listOf(
        "自动", "UTF-8", "GBK", "UTF-16LE", "UTF-16BE", "Big5", "Shift_JIS", "ISO-8859-1",
    )

    private val gb18030: Charset = charsetOrFallback("GB18030", StandardCharsets.UTF_8)
    private val big5: Charset = charsetOrFallback("Big5", StandardCharsets.UTF_8)
    private val shiftJis: Charset = charsetOrFallback("Shift_JIS", StandardCharsets.UTF_8)
    private val latin1: Charset = charsetOrFallback("ISO-8859-1", StandardCharsets.UTF_8)

    private fun charsetOrFallback(name: String, fallback: Charset): Charset = runCatching {
        Charset.forName(name)
    }.getOrDefault(fallback)

    fun charsetFor(label: String): Charset? = when (label) {
        "UTF-8" -> StandardCharsets.UTF_8
        "GBK" -> gb18030
        "UTF-16LE" -> StandardCharsets.UTF_16LE
        "UTF-16BE" -> StandardCharsets.UTF_16BE
        "Big5" -> big5
        "Shift_JIS" -> shiftJis
        "ISO-8859-1" -> latin1
        else -> null
    }

    /** Detect from a file head; [forcedLabel] bypasses auto-detection when non-null. */
    fun detect(bytes: ByteArray, forcedLabel: String? = null): Detected {
        val forced = forcedLabel?.let { charsetFor(it) }
        if (forced != null) {
            return Detected(forced, forcedLabel!!, bomLengthFor(bytes, forced))
        }
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return Detected(StandardCharsets.UTF_8, "UTF-8", 3)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return Detected(StandardCharsets.UTF_16LE, "UTF-16LE", 2)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return Detected(StandardCharsets.UTF_16BE, "UTF-16BE", 2)
        }
        // BOM-less UTF-16: ASCII text has a regular zero/non-zero byte pattern.
        if (bytes.size >= 8) {
            val evenZeros = (0 until 8 step 2).all { bytes[it] == 0.toByte() }
            val oddZeros = (1 until 8 step 2).all { bytes[it] == 0.toByte() }
            val nonZero = bytes.take(8).any { it != 0.toByte() }
            if (nonZero && evenZeros) return Detected(StandardCharsets.UTF_16BE, "UTF-16BE", 0)
            if (nonZero && oddZeros) return Detected(StandardCharsets.UTF_16LE, "UTF-16LE", 0)
        }
        if (strictlyDecodes(bytes, StandardCharsets.UTF_8)) {
            return Detected(StandardCharsets.UTF_8, "UTF-8", 0)
        }
        if (strictlyDecodes(bytes, gb18030)) {
            return Detected(gb18030, "GBK", 0)
        }
        if (strictlyDecodes(bytes, big5)) {
            return Detected(big5, "Big5", 0)
        }
        if (strictlyDecodes(bytes, shiftJis)) {
            return Detected(shiftJis, "Shift_JIS", 0)
        }
        return Detected(StandardCharsets.UTF_8, "UTF-8", 0)
    }

    private fun bomLengthFor(bytes: ByteArray, charset: Charset): Int = when {
        charset == StandardCharsets.UTF_8 && bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> 3
        charset == StandardCharsets.UTF_16LE && bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> 2
        charset == StandardCharsets.UTF_16BE && bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> 2
        else -> 0
    }

    private fun strictlyDecodes(bytes: ByteArray, charset: Charset): Boolean {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(ByteBuffer.wrap(bytes)).toString() }.isSuccess
    }

    /** Decode a complete in-memory buffer (small-file editor path). */
    fun decodeAll(bytes: ByteArray, detected: Detected): String =
        IncrementalTextDecoder(detected.charset).decode(bytes, detected.bomLength, endOfInput = true)

    /** Replace control characters (except tab/LF/CR) that would corrupt the text layout. */
    fun sanitize(value: String): String {
        if (value.none { (it.code < 0x20 && it != '\n' && it != '\r' && it != '\t') || it.code == 0x7F }) {
            return value
        }
        return buildString(value.length) {
            for (char in value) {
                append(
                    if ((char.code < 0x20 && char != '\n' && char != '\r' && char != '\t') || char.code == 0x7F) {
                        '\uFFFD'
                    } else {
                        char
                    },
                )
            }
        }
    }
}

/**
 * Stateful decoder for chunked viewing: a GB18030/Big5 character split across two page
 * boundaries is held inside the decoder until the next chunk arrives instead of becoming
 * a replacement character.
 */
class IncrementalTextDecoder(charset: Charset) {
    private val decoder: CharsetDecoder = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    /** Bytes left unconsumed by the previous chunk (CharsetDecoder leaves them in the input buffer). */
    private var pending = ByteArray(0)

    fun decode(bytes: ByteArray, bomLength: Int = 0, endOfInput: Boolean = false): String {
        val incoming = if (pending.isEmpty()) bytes else pending + bytes
        val inputStart = bomLength.coerceIn(0, incoming.size)
        val input = ByteBuffer.wrap(incoming, inputStart, incoming.size - inputStart)
        val chars = CharBuffer.allocate(maxOf(64, (incoming.size - inputStart) * 2 + 8))
        val result = StringBuilder()
        while (true) {
            val status = decoder.decode(input, chars, endOfInput)
            chars.flip()
            result.append(chars)
            chars.clear()
            if (status.isOverflow) continue
            if (endOfInput && status.isUnderflow) {
                decoder.flush(chars)
                chars.flip()
                result.append(chars)
                chars.clear()
                decoder.reset()
            }
            break
        }
        val remaining = incoming.size - input.position()
        pending = if (endOfInput || remaining <= 0) ByteArray(0)
        else incoming.copyOfRange(input.position(), incoming.size)
        return TextEncoding.sanitize(result.toString())
    }
}
