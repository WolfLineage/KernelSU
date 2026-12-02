package com.vorthas.yusu.data.filemanager

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Lightweight, zero-dependency decoder for Android Binary XML (`RES_XML_TYPE = 0x0003`)
 * and Dalvik DEX headers/class lists (`dex\n`), enabling MT2-style human-readable previews
 * when browsing inside `.apk` archives (`AndroidManifest.xml`, `res/**/*.xml`, `classes.dex`).
 */
object AxmlDecoder {
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_TYPE = 0x0003
    private const val RES_XML_START_NAMESPACE_TYPE = 0x0100
    private const val RES_XML_END_NAMESPACE_TYPE = 0x0101
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103
    private const val RES_XML_CDATA_TYPE = 0x0104
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val UTF8_FLAG = 0x0100

    fun isBinaryXml(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val type = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
        val headerSize = (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8)
        return type == RES_XML_TYPE && headerSize == 8
    }

    fun decode(bytes: ByteArray): String? = runCatching {
        if (!isBinaryXml(bytes)) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val totalSize = buf.getInt(4).coerceAtMost(bytes.size)
        if (totalSize < 8) return null

        var strings: List<String> = emptyList()
        var resourceIds = IntArray(0)
        val nsUriToPrefix = LinkedHashMap<Int, Int>()
        val pendingNamespaces = ArrayList<Pair<String, String>>()
        val out = StringBuilder(minOf(bytes.size * 3, 512 * 1024))
        out.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")

        var depth = 0
        var pos = 8
        while (pos + 8 <= totalSize) {
            val chunkType = buf.getShort(pos).toInt() and 0xFFFF
            val headerSize = buf.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(pos + 4)
            if (chunkSize < 8 || pos + chunkSize > totalSize) break

            when (chunkType) {
                RES_STRING_POOL_TYPE -> {
                    strings = parseStringPool(bytes, pos, headerSize, chunkSize)
                }
                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = (chunkSize - headerSize) / 4
                    if (count > 0 && pos + headerSize + count * 4 <= totalSize) {
                        resourceIds = IntArray(count) { i -> buf.getInt(pos + headerSize + i * 4) }
                    }
                }
                RES_XML_START_NAMESPACE_TYPE -> {
                    if (chunkSize >= 24) {
                        val prefixIdx = buf.getInt(pos + 16)
                        val uriIdx = buf.getInt(pos + 20)
                        nsUriToPrefix[uriIdx] = prefixIdx
                        val p = strings.getOrNull(prefixIdx).orEmpty()
                        val u = strings.getOrNull(uriIdx).orEmpty()
                        if (u.isNotEmpty()) pendingNamespaces += p to u
                    }
                }
                RES_XML_END_NAMESPACE_TYPE -> {
                    if (chunkSize >= 24) {
                        val uriIdx = buf.getInt(pos + 20)
                        nsUriToPrefix.remove(uriIdx)
                    }
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    if (pos + headerSize + 20 <= pos + chunkSize) {
                        val base = pos + headerSize
                        val nsIdx = buf.getInt(base)
                        val nameIdx = buf.getInt(base + 4)
                        val attrStart = buf.getShort(base + 8).toInt() and 0xFFFF
                        val attrSize = (buf.getShort(base + 10).toInt() and 0xFFFF).let { if (it >= 20) it else 20 }
                        val attrCount = buf.getShort(base + 12).toInt() and 0xFFFF

                        val elemName = qualifyName(nsIdx, nameIdx, strings, resourceIds, nsUriToPrefix)
                        indent(out, depth)
                        out.append('<').append(elemName)

                        val totalProps = pendingNamespaces.size + attrCount
                        val multiLine = totalProps > 2
                        for ((p, u) in pendingNamespaces) {
                            if (multiLine) {
                                out.append('\n')
                                indent(out, depth + 2)
                            } else {
                                out.append(' ')
                            }
                            if (p.isEmpty()) out.append("xmlns=\"").append(escapeXml(u)).append('"')
                            else out.append("xmlns:").append(p).append("=\"").append(escapeXml(u)).append('"')
                        }
                        pendingNamespaces.clear()

                        var attrOff = base + attrStart
                        for (i in 0 until attrCount) {
                            if (attrOff + 20 > pos + chunkSize) break
                            val aNs = buf.getInt(attrOff)
                            val aName = buf.getInt(attrOff + 4)
                            val aRaw = buf.getInt(attrOff + 8)
                            val aType = buf.get(attrOff + 15).toInt() and 0xFF
                            val aData = buf.getInt(attrOff + 16)

                            val attrName = qualifyAttrName(aNs, aName, strings, resourceIds, nsUriToPrefix)
                            val attrVal = formatResValue(aType, aData, aRaw, strings)
                            if (multiLine) {
                                out.append('\n')
                                indent(out, depth + 2)
                            } else {
                                out.append(' ')
                            }
                            out.append(attrName).append("=\"").append(escapeXml(attrVal)).append('"')
                            attrOff += attrSize
                        }

                        // Peek ahead: if the immediately following chunk is the matching END_ELEMENT, emit `/>`.
                        val nextPos = pos + chunkSize
                        if (nextPos + 24 <= totalSize &&
                            (buf.getShort(nextPos).toInt() and 0xFFFF) == RES_XML_END_ELEMENT_TYPE
                        ) {
                            val nextHdr = buf.getShort(nextPos + 2).toInt() and 0xFFFF
                            val nextSize = buf.getInt(nextPos + 4)
                            if (nextSize >= 24 && nextPos + nextHdr + 8 <= totalSize &&
                                buf.getInt(nextPos + nextHdr + 4) == nameIdx
                            ) {
                                out.append(" />\n")
                                pos = nextPos + nextSize
                                continue
                            }
                        }

                        out.append(">\n")
                        depth++
                    }
                }
                RES_XML_END_ELEMENT_TYPE -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    if (pos + headerSize + 8 <= pos + chunkSize) {
                        val nsIdx = buf.getInt(pos + headerSize)
                        val nameIdx = buf.getInt(pos + headerSize + 4)
                        val elemName = qualifyName(nsIdx, nameIdx, strings, resourceIds, nsUriToPrefix)
                        indent(out, depth)
                        out.append("</").append(elemName).append(">\n")
                    }
                }
                RES_XML_CDATA_TYPE -> {
                    if (pos + headerSize + 4 <= pos + chunkSize) {
                        val dataIdx = buf.getInt(pos + headerSize)
                        val text = strings.getOrNull(dataIdx).orEmpty().trim()
                        if (text.isNotEmpty()) {
                            indent(out, depth)
                            out.append(escapeXml(text)).append('\n')
                        }
                    }
                }
            }
            pos += chunkSize
        }
        out.toString()
    }.getOrNull()

    private fun parseStringPool(bytes: ByteArray, chunkPos: Int, headerSize: Int, chunkSize: Int): List<String> {
        if (headerSize < 28 || chunkPos + headerSize > bytes.size) return emptyList()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringCount = buf.getInt(chunkPos + 8)
        val flags = buf.getInt(chunkPos + 16)
        val stringsStart = buf.getInt(chunkPos + 20)
        if (stringCount <= 0 || stringCount > 500_000) return emptyList()
        val isUtf8 = (flags and UTF8_FLAG) != 0
        val offsetsPos = chunkPos + headerSize
        val poolDataPos = chunkPos + stringsStart
        val chunkEnd = (chunkPos + chunkSize).coerceAtMost(bytes.size)
        if (offsetsPos + stringCount * 4 > chunkEnd || poolDataPos >= chunkEnd) return emptyList()

        return List(stringCount) { i ->
            val rel = buf.getInt(offsetsPos + i * 4)
            val strPos = poolDataPos + rel
            if (rel < 0 || strPos >= chunkEnd) ""
            else if (isUtf8) readUtf8PoolString(bytes, strPos, chunkEnd)
            else readUtf16PoolString(bytes, buf, strPos, chunkEnd)
        }
    }

    private fun readUtf8PoolString(bytes: ByteArray, start: Int, limit: Int): String {
        var p = start
        // 1. UTF-16 char length (1 or 2 bytes)
        if (p >= limit) return ""
        val first = bytes[p++].toInt() and 0xFF
        if ((first and 0x80) != 0) {
            if (p >= limit) return ""
            p++
        }
        // 2. UTF-8 byte length (1 or 2 bytes)
        if (p >= limit) return ""
        var byteLen = bytes[p++].toInt() and 0xFF
        if ((byteLen and 0x80) != 0) {
            if (p >= limit) return ""
            byteLen = ((byteLen and 0x7F) shl 8) or (bytes[p++].toInt() and 0xFF)
        }
        val safeLen = byteLen.coerceIn(0, limit - p)
        return String(bytes, p, safeLen, Charsets.UTF_8)
    }

    private fun readUtf16PoolString(bytes: ByteArray, buf: ByteBuffer, start: Int, limit: Int): String {
        var p = start
        if (p + 2 > limit) return ""
        var charLen = buf.getShort(p).toInt() and 0xFFFF
        p += 2
        if ((charLen and 0x8000) != 0) {
            if (p + 2 > limit) return ""
            charLen = ((charLen and 0x7FFF) shl 16) or (buf.getShort(p).toInt() and 0xFFFF)
            p += 2
        }
        val byteLen = (charLen * 2).coerceIn(0, limit - p)
        return String(bytes, p, byteLen, Charsets.UTF_16LE)
    }

    private fun qualifyName(
        nsIdx: Int,
        nameIdx: Int,
        strings: List<String>,
        resourceIds: IntArray,
        nsUriToPrefix: Map<Int, Int>,
    ): String {
        val raw = strings.getOrNull(nameIdx)?.takeIf { it.isNotEmpty() }
            ?: resourceIds.getOrNull(nameIdx)?.let(::frameworkAttrName)
            ?: "tag_$nameIdx"
        val prefix = nsUriToPrefix[nsIdx]?.let { strings.getOrNull(it) }?.takeIf { it.isNotEmpty() }
        return if (prefix != null && !raw.contains(':')) "$prefix:$raw" else raw
    }

    private fun qualifyAttrName(
        nsIdx: Int,
        nameIdx: Int,
        strings: List<String>,
        resourceIds: IntArray,
        nsUriToPrefix: Map<Int, Int>,
    ): String {
        val resId = resourceIds.getOrNull(nameIdx) ?: 0
        val base = strings.getOrNull(nameIdx)?.takeIf { it.isNotEmpty() }
            ?: (if (resId != 0) frameworkAttrName(resId) else null)
            ?: "attr_$nameIdx"
        val prefix = nsUriToPrefix[nsIdx]?.let { strings.getOrNull(it) }?.takeIf { it.isNotEmpty() }
            ?: if ((resId ushr 24) == 0x01 && !base.contains(':')) "android" else null
        return if (prefix != null && !base.contains(':')) "$prefix:$base" else base
    }

    private fun formatResValue(type: Int, data: Int, rawIdx: Int, strings: List<String>): String {
        if (type == 0x03) {
            return strings.getOrNull(data) ?: strings.getOrNull(rawIdx).orEmpty()
        }
        rawIdx.takeIf { it >= 0 }?.let { strings.getOrNull(it) }?.takeIf { it.isNotEmpty() }?.let { return it }
        return when (type) {
            0x00 -> ""
            0x01 -> if (data == 0) "@null" else String.format(Locale.ROOT, "@0x%08x", data)
            0x02 -> String.format(Locale.ROOT, "?0x%08x", data)
            0x04 -> java.lang.Float.intBitsToFloat(data).toString()
            0x05 -> formatComplex(data, isFraction = false)
            0x06 -> formatComplex(data, isFraction = true)
            0x10 -> data.toString()
            0x11 -> String.format(Locale.ROOT, "0x%x", data)
            0x12 -> if (data != 0) "true" else "false"
            0x1C, 0x1E -> String.format(Locale.ROOT, "#%08x", data)
            0x1D, 0x1F -> String.format(Locale.ROOT, "#%06x", data and 0xFFFFFF)
            else -> String.format(Locale.ROOT, "0x%x", data)
        }
    }

    private val RADIX_MULTS = floatArrayOf(
        1.0f / (1 shl 0),
        1.0f / (1 shl 7),
        1.0f / (1 shl 15),
        1.0f / (1 shl 23),
    )
    private val DIMEN_UNITS = arrayOf("px", "dp", "sp", "pt", "in", "mm")
    private val FRACTION_UNITS = arrayOf("%", "%p")

    private fun formatComplex(data: Int, isFraction: Boolean): String {
        val mantissa = data and 0xFFFFFF00.toInt()
        val radix = (data shr 4) and 0x3
        val unitIdx = data and 0xF
        val value = (mantissa shr 8) * RADIX_MULTS[radix] * (if (isFraction) 100f else 1f)
        val unit = if (isFraction) FRACTION_UNITS.getOrElse(unitIdx) { "%" }
        else DIMEN_UNITS.getOrElse(unitIdx) { "px" }
        val clean = if (value == value.toLong().toFloat()) value.toLong().toString()
        else String.format(Locale.ROOT, "%.2f", value)
        return clean + unit
    }

    private fun indent(sb: StringBuilder, depth: Int) {
        repeat(depth * 2) { sb.append(' ') }
    }

    private fun escapeXml(s: String): String {
        if (s.none { it == '&' || it == '<' || it == '>' || it == '"' }) return s
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** Common `android.R.attr` IDs (`0x0101xxxx`) used when an APK strips attribute names from StringPool. */
    private fun frameworkAttrName(resId: Int): String = when (resId) {
        0x01010000 -> "theme"
        0x01010001 -> "label"
        0x01010002 -> "icon"
        0x01010003 -> "name"
        0x01010006 -> "permission"
        0x0101000e -> "enabled"
        0x0101000f -> "debuggable"
        0x01010010 -> "exported"
        0x01010011 -> "process"
        0x01010012 -> "taskAffinity"
        0x01010013 -> "allowTaskReparenting"
        0x01010018 -> "authorities"
        0x0101001b -> "grantUriPermissions"
        0x0101001c -> "priority"
        0x0101001d -> "launchMode"
        0x0101001e -> "screenOrientation"
        0x0101001f -> "configChanges"
        0x01010020 -> "description"
        0x01010024 -> "value"
        0x01010025 -> "resource"
        0x01010026 -> "mimeType"
        0x01010027 -> "scheme"
        0x01010028 -> "host"
        0x01010029 -> "port"
        0x0101002a -> "path"
        0x0101002b -> "pathPrefix"
        0x0101002c -> "pathPattern"
        0x010100d0 -> "id"
        0x010100f4 -> "layout_width"
        0x010100f5 -> "layout_height"
        0x0101020c -> "minSdkVersion"
        0x0101021b -> "versionCode"
        0x0101021c -> "versionName"
        0x01010270 -> "targetSdkVersion"
        0x01010280 -> "allowBackup"
        0x010102b7 -> "installLocation"
        0x010102d3 -> "hardwareAccelerated"
        0x01010398 -> "largeHeap"
        0x010103af -> "supportsRtl"
        0x010104ec -> "extractNativeLibs"
        0x01010505 -> "directBootAware"
        0x0101052c -> "roundIcon"
        0x01010572 -> "compileSdkVersion"
        0x01010573 -> "compileSdkVersionCodename"
        else -> String.format(Locale.ROOT, "attr_0x%08x", resId)
    }
}

/**
 * Summarises a Dalvik `.dex` file (header counts + class descriptor list) without loading
 * bytecode into UTF-8 text buffers.
 */
object DexSummaryDecoder {
    fun isDex(bytes: ByteArray): Boolean =
        bytes.size >= 112 &&
            bytes[0] == 'd'.code.toByte() &&
            bytes[1] == 'e'.code.toByte() &&
            bytes[2] == 'x'.code.toByte() &&
            bytes[3] == '\n'.code.toByte()

    fun summarize(bytes: ByteArray, maxClasses: Int = 2000): String? = runCatching {
        if (!isDex(bytes)) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val version = String(bytes, 4, 3, Charsets.US_ASCII)
        val fileSize = buf.getInt(32).toLong() and 0xFFFFFFFFL
        val stringIdsSize = buf.getInt(56)
        val stringIdsOff = buf.getInt(60)
        val typeIdsSize = buf.getInt(64)
        val typeIdsOff = buf.getInt(68)
        val protoIdsSize = buf.getInt(72)
        val fieldIdsSize = buf.getInt(80)
        val methodIdsSize = buf.getInt(88)
        val classDefsSize = buf.getInt(96)
        val classDefsOff = buf.getInt(100)

        val sb = StringBuilder(16 * 1024)
        sb.append("// Dalvik Executable (DEX ").append(version).append(")\n")
        sb.append("// 文件大小: ").append(fileSize).append(" B\n")
        sb.append("// 字符串数: ").append(stringIdsSize)
            .append("  类型数: ").append(typeIdsSize)
            .append("  原型数: ").append(protoIdsSize).append('\n')
        sb.append("// 字段数: ").append(fieldIdsSize)
            .append("  方法数: ").append(methodIdsSize)
            .append("  类定义数: ").append(classDefsSize).append("\n\n")

        fun readDexString(strIdx: Int): String? {
            if (strIdx !in 0 until stringIdsSize) return null
            val idOff = stringIdsOff + strIdx * 4
            if (idOff < 0 || idOff + 4 > bytes.size) return null
            var dataOff = buf.getInt(idOff)
            if (dataOff <= 0 || dataOff >= bytes.size) return null
            // Skip ULEB128 utf16_size
            var shift = 0
            while (dataOff < bytes.size) {
                val b = bytes[dataOff++].toInt() and 0xFF
                if ((b and 0x80) == 0 || shift >= 28) break
                shift += 7
            }
            var end = dataOff
            while (end < bytes.size && bytes[end].toInt() != 0) end++
            return String(bytes, dataOff, (end - dataOff).coerceAtMost(512), Charsets.UTF_8)
        }

        val shown = minOf(classDefsSize.coerceAtLeast(0), maxClasses)
        for (i in 0 until shown) {
            val cOff = classDefsOff + i * 32
            if (cOff < 0 || cOff + 32 > bytes.size) break
            val classTypeIdx = buf.getInt(cOff)
            if (classTypeIdx !in 0 until typeIdsSize) continue
            val tOff = typeIdsOff + classTypeIdx * 4
            if (tOff < 0 || tOff + 4 > bytes.size) continue
            val descStrIdx = buf.getInt(tOff)
            val desc = readDexString(descStrIdx) ?: continue
            val pretty = if (desc.startsWith('L') && desc.endsWith(';')) {
                desc.substring(1, desc.length - 1).replace('/', '.')
            } else {
                desc
            }
            sb.append("class ").append(pretty).append('\n')
        }
        if (classDefsSize > shown) {
            sb.append("\n// ... 其余 ").append(classDefsSize - shown).append(" 个类已省略\n")
        }
        sb.toString()
    }.getOrNull()
}
