package dev.shinsou.kmp.crypto

import com.ionspin.kotlin.crypto.LibsodiumInitializer
import com.ionspin.kotlin.crypto.pwhash.crypto_pwhash_argon2id_ALG_ARGON2ID13
import com.sun.jna.Library
import com.sun.jna.Native
import java.lang.reflect.Proxy

/**
 * 取得綁定已載入的 libsodium（JNA proxy 背後的 NativeLibrary），直接以 byte[] 呼叫 crypto_pwhash，
 * 避開綁定以字元數計算密碼長度的問題（見 expect 宣告）。
 */
internal actual fun platformPwhashArgon2id13(
    password: ByteArray,
    salt: ByteArray,
    opslimit: Long,
    memlimitBytes: Int,
    outLen: Int,
): ByteArray {
    val handler = Proxy.getInvocationHandler(LibsodiumInitializer.sodiumJna) as Library.Handler
    val function = handler.nativeLibrary.getFunction("crypto_pwhash")
    val out = ByteArray(outLen)
    // JNA 不接受 0 長度陣列作為有效指標的保證，空密碼以 1 byte 緩衝配 0 長度傳入。
    val passwordBuffer = if (password.isEmpty()) ByteArray(1) else password
    // size_t 在 32 位元平台（armv7）是 32 bits，其餘是 64 bits。
    val memlimit: Any = if (Native.SIZE_T_SIZE == Long.SIZE_BYTES) memlimitBytes.toLong() else memlimitBytes
    val code = function.invokeInt(
        arrayOf(
            out, outLen.toLong(), passwordBuffer, password.size.toLong(), salt,
            opslimit, memlimit, crypto_pwhash_argon2id_ALG_ARGON2ID13,
        ),
    )
    check(code == 0) { "libsodium crypto_pwhash failed ($code)" }
    return out
}
