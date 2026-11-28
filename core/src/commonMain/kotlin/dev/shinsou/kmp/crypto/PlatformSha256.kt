package dev.shinsou.kmp.crypto

/**
 * SHA-256 by what the platform has: `MessageDigest` on the JVM (which uses the CPU's SHA instructions where it can), CommonCrypto on iOS.
 * Hashing the bodies of an EPUB's files is most of what reading one costs; this is several times faster than [Sha256.Portable].
 * [update] any number of times, then [finish] once ([Sha256.Incremental] checks both).
 */
internal expect class PlatformSha256() {
    fun update(input: ByteArray, offset: Int, length: Int)

    fun finish(): ByteArray
}
