package dev.shinsou.kmp.crypto.e2ee

import platform.Foundation.NSString
import platform.Foundation.precomposedStringWithCanonicalMapping

@Suppress("CAST_NEVER_SUCCEEDS")
internal actual fun normalizeNfc(text: String): String = (text as NSString).precomposedStringWithCanonicalMapping
