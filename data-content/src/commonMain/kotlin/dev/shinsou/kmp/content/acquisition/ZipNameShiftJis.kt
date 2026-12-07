package dev.shinsou.kmp.content.acquisition

/** The bytes of a ZIP entry name read as Shift_JIS (Windows code page 932), or null when they are not valid in it: only for the name encoding a user chooses ([dev.shinsou.kmp.contract.ZipNameEncoding]). */
internal expect fun decodeShiftJisName(bytes: ByteArray): String?
