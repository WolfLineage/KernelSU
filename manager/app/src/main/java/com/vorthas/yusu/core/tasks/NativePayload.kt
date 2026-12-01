package com.vorthas.yusu.core.tasks

import androidx.annotation.Keep

@Keep
interface RangeSource {
    fun size(): Long
    fun readRange(offset: Long, length: Int): ByteArray?
}

@Keep
interface LineCallback {
    fun onLine(line: String)
}

@Keep
class NativeProbeResult(
    val partitions: Array<String>,
    val kmi: String?,
)

@Keep
object NativePayload {
    init {
        System.loadLibrary("yscore")
    }

    external fun nativeProbeZip(source: RangeSource, withKmi: Boolean, progress: LineCallback?): NativeProbeResult
    external fun nativeProbePayload(source: RangeSource, withKmi: Boolean, progress: LineCallback?): NativeProbeResult
    external fun nativeExtractFromZip(source: RangeSource, target: String, outPath: String, console: LineCallback?)
    external fun nativeExtractPayload(source: RangeSource, target: String, outPath: String, console: LineCallback?)
    external fun nativeParseKmiFromBootFile(path: String): String?
    external fun nativeParseKmiFromBootSource(source: RangeSource): String?
    external fun nativeParseKmiFromBootData(data: ByteArray, fromPrefixOffset: Int): String?
    external fun nativeScanKmi(data: ByteArray): String?
}
