package com.vorthas.yusu.data.filemanager

import androidx.annotation.Keep
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

@Keep
class NativeArchiveItem(
    val name: String,
    val size: Long,
    val isDirectory: Boolean,
)

@Keep
interface ArchiveIoBridge {
    fun openRead(path: String): InputStream
    fun mkdirs(path: String)
    fun openWrite(path: String): OutputStream
    fun deleteFile(path: String)
}

@Keep
interface IntProgressCallback {
    fun onProgress(count: Int)
}

class NativeCancelToken : Closeable {
    @Volatile
    private var handle: Long = NativeArchive.nativeCreateCancelToken()
    private val closed = AtomicBoolean(false)

    fun rawHandle(): Long = if (closed.get()) 0L else handle

    fun cancel() {
        val h = handle
        if (h != 0L && !closed.get()) {
            NativeArchive.nativeCancel(h)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            val h = handle
            handle = 0L
            if (h != 0L) NativeArchive.nativeDestroyCancelToken(h)
        }
    }
}

@Keep
object NativeArchive {
    const val FORMAT_ZIP = 0
    const val FORMAT_TAR = 1
    const val FORMAT_SEVEN_Z = 2

    init {
        System.loadLibrary("yscore")
    }

    external fun nativeCreateCancelToken(): Long
    external fun nativeCancel(token: Long)
    external fun nativeDestroyCancelToken(token: Long)
    external fun nativeListLocal(localPath: String, pathHint: String, limit: Int): Array<NativeArchiveItem>
    external fun nativeExtractEntryLocal(localPath: String, pathHint: String, entryName: String, outPath: String, maxBytes: Long)
    external fun nativeExtract(
        archiveLocalPath: String?,
        archivePath: String,
        targetDir: String,
        directFsOut: Boolean,
        ioBridge: ArchiveIoBridge?,
        cancelToken: Long,
    ): LongArray
    external fun nativeCompress(
        sourceNames: Array<String>,
        sourcePaths: Array<String?>,
        sourceIsDir: BooleanArray,
        sourceSizes: LongArray,
        outPath: String,
        sevenZTempPath: String?,
        format: Int,
        directFsIn: Boolean,
        directFsOut: Boolean,
        ioBridge: ArchiveIoBridge?,
        cancelToken: Long,
        progress: IntProgressCallback?,
    ): LongArray
}
