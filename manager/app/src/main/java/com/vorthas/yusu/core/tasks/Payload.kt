package com.vorthas.yusu.core.tasks

import com.vorthas.yusu.core.utils.DataSourceChannel
import java.io.File
import java.io.IOException

class Payload(private val channel: DataSourceChannel) {
    @Throws(IOException::class)
    fun extract(
        outputFile: File,
        partitionName: String,
        console: (String) -> Unit,
        logger: (String) -> Unit,
    ) {
        NativePayload.nativeExtractPayload(
            channel,
            partitionName,
            outputFile.absolutePath,
            object : LineCallback {
                override fun onLine(line: String) {
                    console(line)
                    if (logger !== console) {
                        logger(line)
                    }
                }
            },
        )
    }

    @Throws(IOException::class)
    fun partitionNames(): List<String> {
        return NativePayload.nativeProbePayload(channel, false, null).partitions.toList()
    }

    /**
     * Extracts the KMI from the payload's boot partition with minimal reads.
     * A miss means "unknown": the install page asks for a KMI manually and
     * remote downloads pass an explicit --kmi to ksud.
     */
    @Throws(IOException::class)
    fun kernelKmi(onProgress: ((String) -> Unit)? = null): String? {
        val callback = onProgress?.let { cb ->
            object : LineCallback {
                override fun onLine(line: String) = cb(line)
            }
        }
        return NativePayload.nativeProbePayload(channel, true, callback).kmi
    }
}
