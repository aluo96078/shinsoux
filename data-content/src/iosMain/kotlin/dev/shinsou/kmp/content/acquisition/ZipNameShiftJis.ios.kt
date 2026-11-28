package dev.shinsou.kmp.content.acquisition

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSShiftJISStringEncoding
import platform.Foundation.NSString
import platform.Foundation.create
import platform.Foundation.dataWithBytesNoCopy

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal actual fun decodeShiftJisName(bytes: ByteArray): String? = when {
    bytes.isEmpty() -> ""
    else -> bytes.usePinned { pinned ->
        // No copy: the data only lives while the array is pinned, and NSString copies what it decodes.
        val data = NSData.dataWithBytesNoCopy(bytes = pinned.addressOf(0), length = bytes.size.toULong(), freeWhenDone = false)
        NSString.create(data = data, encoding = NSShiftJISStringEncoding)?.toString()
    }
}
