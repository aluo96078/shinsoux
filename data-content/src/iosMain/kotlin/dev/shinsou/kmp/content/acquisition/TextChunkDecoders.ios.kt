package dev.shinsou.kmp.content.acquisition

internal actual fun createLegacyChunkDecoder(encoding: SourceTextEncoding): TextChunkDecoder? =
    when (encoding) {
        SourceTextEncoding.GB18030, SourceTextEncoding.BIG5 -> ScanningLegacyChunkDecoder(encoding)
        else -> null
    }
