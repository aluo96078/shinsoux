package dev.shinsou.kmp.content.acquisition

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.IllegalCharsetNameException
import java.nio.charset.UnsupportedCharsetException

internal actual fun decodeShiftJisName(bytes: ByteArray): String? = try {
    Charset.forName("windows-31j").newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (_: CharacterCodingException) {
    null
} catch (_: UnsupportedCharsetException) {
    null
} catch (_: IllegalCharsetNameException) {
    null
}
