@file:OptIn(ExperimentalForeignApi::class)

package dev.shinsou.kmp.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256_CTX
import platform.CoreCrypto.CC_SHA256_Final
import platform.CoreCrypto.CC_SHA256_Init
import platform.CoreCrypto.CC_SHA256_Update

internal actual class PlatformSha256 actual constructor() {
    // The context is plain data with no pointers into itself, so it lives in a byte array and is pinned for each call.
    private val context = ByteArray(sizeOf<CC_SHA256_CTX>().toInt())

    init {
        context.usePinned { CC_SHA256_Init(it.addressOf(0).reinterpret()) }
    }

    actual fun update(input: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        context.usePinned { ctx ->
            input.usePinned { data ->
                CC_SHA256_Update(ctx.addressOf(0).reinterpret(), data.addressOf(offset), length.toUInt())
            }
        }
    }

    actual fun finish(): ByteArray {
        val digest = ByteArray(DIGEST_BYTES)
        context.usePinned { ctx ->
            digest.usePinned { out -> CC_SHA256_Final(out.addressOf(0).reinterpret(), ctx.addressOf(0).reinterpret()) }
        }
        return digest
    }

    private companion object {
        const val DIGEST_BYTES = 32
    }
}
