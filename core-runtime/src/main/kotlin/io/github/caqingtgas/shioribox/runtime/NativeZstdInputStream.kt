package io.github.caqingtgas.shioribox.runtime

import java.io.IOException
import java.io.InputStream

/**
 * Streaming Zstandard decompressor backed by our NDK-compiled `libvnzstd.so`
 * (Meta Zstandard v1.5.7, 16 KiB ELF LOAD & GNU_RELRO aligned).
 */
class NativeZstdInputStream(private val source: InputStream) : InputStream() {

    private var handle: Long = nativeCreateDStream()
    private val inBuf: ByteArray
    private var inPos = 0
    private var inLimit = 0
    private var sourceEof = false
    private var inFrame = false
    private var frameFinished = true
    private var closed = false
    private val stateOut = IntArray(2)
    private val singleByte = ByteArray(1)

    init {
        if (handle == 0L) {
            throw IOException("Failed to allocate native ZSTD_DStream")
        }
        val recIn = nativeRecommendedInSize().coerceIn(4096, 256 * 1024)
        inBuf = ByteArray(recIn)
    }

    override fun read(): Int {
        val n = read(singleByte, 0, 1)
        return if (n <= 0) -1 else (singleByte[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw IOException("Stream closed")
        if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
        if (len == 0) return 0

        while (true) {
            if (inPos >= inLimit && !sourceEof) {
                val r = source.read(inBuf, 0, inBuf.size)
                if (r < 0) {
                    sourceEof = true
                    inPos = 0
                    inLimit = 0
                } else if (r > 0) {
                    inPos = 0
                    inLimit = r
                }
            }

            if (inPos >= inLimit && sourceEof) {
                if (inFrame && !frameFinished) {
                    throw IOException("Unexpected EOF inside Zstandard frame")
                }
                return -1
            }

            val beforeInPos = inPos
            val produced = nativeDecompressStep(
                handle = handle,
                srcArray = inBuf,
                srcPos = inPos,
                srcLimit = inLimit,
                dstArray = b,
                dstOffset = off,
                dstLen = len,
                stateOut = stateOut,
            )
            inPos = stateOut[0]
            val frameDone = stateOut[1] == 1
            if (inPos > beforeInPos || produced > 0) {
                inFrame = true
                frameFinished = frameDone
            }
            if (frameDone) {
                inFrame = false
                frameFinished = true
            }
            if (produced > 0) {
                return produced
            }
            if (inPos == beforeInPos && sourceEof) {
                if (inFrame && !frameFinished) {
                    throw IOException("Truncated Zstandard frame")
                }
                return -1
            }
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            val h = handle
            handle = 0L
            if (h != 0L) {
                nativeFreeDStream(h)
            }
            source.close()
        }
    }

    companion object {
        init {
            System.loadLibrary("vnzstd")
        }

        @JvmStatic
        private external fun nativeCreateDStream(): Long

        @JvmStatic
        private external fun nativeFreeDStream(handle: Long)

        @JvmStatic
        private external fun nativeRecommendedInSize(): Int

        @JvmStatic
        private external fun nativeDecompressStep(
            handle: Long,
            srcArray: ByteArray,
            srcPos: Int,
            srcLimit: Int,
            dstArray: ByteArray,
            dstOffset: Int,
            dstLen: Int,
            stateOut: IntArray,
        ): Int
    }
}
