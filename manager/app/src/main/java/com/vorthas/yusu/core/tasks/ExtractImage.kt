package com.vorthas.yusu.core.tasks

import com.vorthas.yusu.core.utils.DataSourceChannel
import java.io.File
import java.io.IOException

data class ProbeResult(
    val partitions: List<String>,
    val kmi: String?,
)

class ExtractImage(
    private val outFile: File,
    private val onConsole: (String) -> Unit,
) {
    @Throws(IOException::class)
    fun consume(channel: DataSourceChannel, target: String) {
        NativePayload.nativeExtractFromZip(
            channel,
            target,
            outFile.absolutePath,
            toLineCallback(onConsole),
        )
    }

    @Throws(IOException::class)
    fun consumePayload(channel: DataSourceChannel, target: String) {
        NativePayload.nativeExtractPayload(
            channel,
            target,
            outFile.absolutePath,
            toLineCallback(onConsole),
        )
    }

    companion object {
        @Throws(IOException::class)
        fun probe(
            channel: DataSourceChannel,
            withKmi: Boolean = true,
            onProgress: ((String) -> Unit)? = null,
        ): ProbeResult {
            val result = NativePayload.nativeProbeZip(
                channel,
                withKmi,
                onProgress?.let(::toLineCallback),
            )
            return ProbeResult(result.partitions.toList(), result.kmi)
        }

        @Throws(IOException::class)
        fun probePayload(
            channel: DataSourceChannel,
            withKmi: Boolean = true,
            onProgress: ((String) -> Unit)? = null,
        ): ProbeResult {
            val result = NativePayload.nativeProbePayload(
                channel,
                withKmi,
                onProgress?.let(::toLineCallback),
            )
            return ProbeResult(result.partitions.toList(), result.kmi)
        }

        private fun toLineCallback(handler: (String) -> Unit): LineCallback = object : LineCallback {
            override fun onLine(line: String) = handler(line)
        }
    }
}
