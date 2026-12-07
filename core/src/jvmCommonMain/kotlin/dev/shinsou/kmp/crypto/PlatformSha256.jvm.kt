package dev.shinsou.kmp.crypto

import java.security.MessageDigest

internal actual class PlatformSha256 actual constructor() {
    @Suppress("UnusedPrivateProperty") // Used by the members below; detekt does not follow the use through an actual class.
    private val digest = MessageDigest.getInstance("SHA-256")

    actual fun update(input: ByteArray, offset: Int, length: Int) {
        digest.update(input, offset, length)
    }

    actual fun finish(): ByteArray = digest.digest()
}
