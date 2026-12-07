@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package dev.shinsou.kmp.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import libsodium.crypto_pwhash
import libsodium.crypto_pwhash_ALG_ARGON2ID13

/** 直接以位元組呼叫 libsodium（見 expect 宣告：綁定的 String 版會截斷非 ASCII 密碼）。 */
internal actual fun platformPwhashArgon2id13(
    password: ByteArray,
    salt: ByteArray,
    opslimit: Long,
    memlimitBytes: Int,
    outLen: Int,
): ByteArray {
    val out = ByteArray(outLen)
    // cinterop 把 const char* 轉成 String（以 UTF-8 編碼傳出）；長度則明確傳入 UTF-8 位元組數。
    val text = password.decodeToString()
    val code = out.usePinned { o ->
        salt.usePinned { s ->
            crypto_pwhash(
                o.addressOf(0).reinterpret<UByteVar>(), outLen.convert(),
                text, password.size.convert(),
                s.addressOf(0).reinterpret<UByteVar>(), opslimit.convert(), memlimitBytes.convert(),
                crypto_pwhash_ALG_ARGON2ID13,
            )
        }
    }
    check(code == 0) { "libsodium crypto_pwhash failed ($code)" }
    return out
}
