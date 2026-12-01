package com.vorthas.yusu.core.tasks

import com.vorthas.yusu.core.utils.DataSourceChannel
import java.io.File

/**
 * Mirrors ksud's parse_kmi_from_boot: touches only the boot header plus the
 * kernel block to find the KMI (e.g. "android15-6.6").
 */
object BootKernelVersion {
    fun parseKmiFromBoot(file: File): String? {
        return NativePayload.nativeParseKmiFromBootFile(file.absolutePath)
    }

    /**
     * KMI from a range-readable channel (HTTP Range or local file), touching
     * only the boot header plus a small banner probe.
     */
    fun parseKmiFromBoot(channel: DataSourceChannel): String? {
        return NativePayload.nativeParseKmiFromBootSource(channel)
    }

    /**
     * Parses a partial boot image prefix; [data] must start at offset 0.
     * [fromPrefixOffset] skips already-scanned bytes so the op-walking probe
     * stays cheap when the banner is deep.
     */
    fun parseKmiFromBootData(data: ByteArray, fromPrefixOffset: Int = 0): String? {
        return NativePayload.nativeParseKmiFromBootData(data, fromPrefixOffset)
    }

    /**
     * Scans arbitrary bytes, e.g. a single op's uncompressed chunk.
     */
    fun scanKmi(buffer: ByteArray): String? {
        return NativePayload.nativeScanKmi(buffer)
    }
}
