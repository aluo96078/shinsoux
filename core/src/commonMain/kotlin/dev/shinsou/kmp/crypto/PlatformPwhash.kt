package dev.shinsou.kmp.crypto

/**
 * libsodium `crypto_pwhash`（Argon2id13）直接以位元組呼叫。
 *
 * ionspin 綁定的 `PasswordHash.pwhash` 只收 String，且以 `String.length`（字元數）當作密碼長度，
 * 非 ASCII 密語（例如中文）會被截斷，與 Go／網頁不一致；所以改由各平台直接呼叫 libsodium。
 * 呼叫端已確認 libsodium 初始化完成。
 */
internal expect fun platformPwhashArgon2id13(
    password: ByteArray,
    salt: ByteArray,
    opslimit: Long,
    memlimitBytes: Int,
    outLen: Int,
): ByteArray
