package dev.shinsou.kmp.content.acquisition

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.posix.memcpy
import platform.zlib.MAX_WBITS
import platform.zlib.Z_BUF_ERROR
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2
import platform.zlib.z_stream

/**
 * A `z_stream` driven call by call. The compressed bytes of [setInput] are copied into a native buffer (zlib keeps a
 * pointer into its input between calls, and a Kotlin array may move); the output is pinned for the one call.
 */
@OptIn(ExperimentalForeignApi::class)
internal actual class RawInflater actual constructor() {
    private val stream = nativeHeap.alloc<z_stream>()
    private var input: CPointer<ByteVar>? = null
    private var inputCapacity = 0
    private var closed = false
    private var finished = false

    init {
        stream.zalloc = null
        stream.zfree = null
        stream.opaque = null
        stream.next_in = null
        stream.avail_in = 0u
        stream.next_out = null
        stream.avail_out = 0u
        val initialized = inflateInit2(stream.ptr, -MAX_WBITS)
        if (initialized != Z_OK) nativeHeap.free(stream.rawPtr)
        require(initialized == Z_OK) { "Could not initialize EPUB DEFLATE stream" }
    }

    actual val isFinished: Boolean get() = finished

    actual val needsInput: Boolean get() = !finished && stream.avail_in.toInt() == 0

    actual val remainingInput: Int get() = stream.avail_in.toInt()

    actual fun setInput(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && length <= bytes.size - offset) { "EPUB DEFLATE input range is invalid" }
        check(!closed) { "The inflater is closed" }
        require(stream.avail_in.toInt() == 0 || finished) { "The EPUB DEFLATE input given before is not used up" }
        if (length > inputCapacity) {
            // The new buffer first: if the allocation fails, the old one is still what `input` points at.
            val replacement = nativeHeap.allocArray<ByteVar>(length)
            input?.let { nativeHeap.free(it.rawValue) }
            input = replacement
            inputCapacity = length
        }
        if (length > 0) {
            bytes.usePinned { pinned -> memcpy(input, pinned.addressOf(offset), length.convert()) }
        }
        stream.next_in = input?.reinterpret()
        stream.avail_in = length.convert()
    }

    actual fun inflate(output: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length > 0 && length <= output.size - offset) { "EPUB DEFLATE output range is invalid" }
        check(!closed) { "The inflater is closed" }
        return if (finished) 0 else inflateInto(output, offset, length)
    }

    private fun inflateInto(output: ByteArray, offset: Int, length: Int): Int = output.usePinned { pinned ->
        stream.next_out = pinned.addressOf(offset).reinterpret()
        stream.avail_out = length.convert()
        val result = inflate(stream.ptr, Z_NO_FLUSH)
        val produced = length - stream.avail_out.toInt()
        finished = result == Z_STREAM_END
        // No progress is possible with the input used up (the caller feeds more); any other state than "go on" is a bad stream.
        val noProgress = result == Z_BUF_ERROR && produced == 0 && stream.avail_in.toInt() == 0
        require(result == Z_OK || finished || noProgress) { "EPUB DEFLATE stream is malformed" }
        produced
    }

    actual fun close() {
        if (!closed) {
            closed = true
            inflateEnd(stream.ptr)
            input?.let { nativeHeap.free(it.rawValue) }
            input = null
            nativeHeap.free(stream.rawPtr)
        }
    }
}
