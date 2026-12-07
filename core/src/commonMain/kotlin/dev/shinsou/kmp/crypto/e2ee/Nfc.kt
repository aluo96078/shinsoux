package dev.shinsou.kmp.crypto.e2ee

/** Unicode NFC 正規化（密語 wrap 用，spec §5.2）。各平台使用系統實作。 */
internal expect fun normalizeNfc(text: String): String
